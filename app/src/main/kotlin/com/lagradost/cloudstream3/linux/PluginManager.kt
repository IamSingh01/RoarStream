package com.lagradost.cloudstream3.linux

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.extractorApis
import android.content.res.Resources
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Same fields as upstream PluginData, plus the repository it came from. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PluginData(
    val internalName: String,
    val url: String? = null,
    val isOnline: Boolean = false,
    val filePath: String = "",
    val version: Int = 0,
    val repositoryUrl: String? = null,
    val name: String? = null,
    val tvTypes: List<String>? = null,
)

class LoadedPlugin(
    val data: PluginData,
    val manifest: BasePlugin.Manifest,
    val instance: BasePlugin,
    val loader: PluginClassLoader,
) {
    val providers: List<MainAPI> get() = APIHolder.allProviders.filter { it.sourcePlugin == instance.filename }
    val extractorCount: Int get() = extractorApis.count { it.sourcePlugin == instance.filename }
    /** Placeholder Android/app classes this extension linked against; these APIs are not implemented. */
    val compatibilityStubs: List<String> get() = loader.generatedCompatibilityStubs.toList()
}

data class LoadProgress(val done: Int, val total: Int) {
    val running: Boolean get() = done < total
}

data class ExtensionLoadStatus(val internalName: String, val name: String, val state: String, val detail: String = "")

object PluginManager {
    private const val PLUGINS_KEY = "PLUGINS_KEY"
    private val prefs get() = Platform.context.getSharedPrefs()

    val loaded = ConcurrentHashMap<String, LoadedPlugin>()
    val failures = ConcurrentHashMap<String, Throwable>()
    @Volatile var installedTypesRefreshAttempted: Boolean = false
        private set

    private val _progress = MutableStateFlow(LoadProgress(0, 0))
    val progress: StateFlow<LoadProgress> = _progress
    private val _loadReport = MutableStateFlow<List<ExtensionLoadStatus>>(emptyList())
    val loadReport: StateFlow<List<ExtensionLoadStatus>> = _loadReport
    private val reportLock = Any()
    private fun report(status: ExtensionLoadStatus) = synchronized(reportLock) {
        _loadReport.value = _loadReport.value.filterNot { it.internalName == status.internalName } + status
    }
    /** Bumped whenever the set of providers changes, so screens can refresh. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    // Provider registration is independent from Home network requests. A slow Home feed
    // must not delay loading the remaining installed extensions.
    private val _initialLoadComplete = MutableStateFlow(false)
    val initialLoadComplete: StateFlow<Boolean> = _initialLoadComplete

    private fun changed() {
        _version.value++
    }

    /** For other provider sources (Stremio add-ons, profile switches) to refresh screens too. */
    fun bumpVersion() = changed()

    /** register* calls in Plugin.load mutate global lists; translation and class loading stay parallel. */
    private val registerLock = Any()
    private val loadLocks = ConcurrentHashMap<String, Mutex>()
    // Plugin registration uses a JVM monitor; cap background loaders and keep them off Engine's provider workers.
    private val extensionLoadSemaphore = Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(4, 8))

    fun installed(): List<PluginData> =
        prefs.getString(PLUGINS_KEY, null)?.let { mapper.readValue<List<PluginData>>(it) } ?: emptyList()

    /** Refresh lightweight repository metadata for installed extensions without loading their code. */
    suspend fun refreshInstalledTypes(): Boolean {
        installedTypesRefreshAttempted = true
        val current = installed()
        if (current.none { it.isOnline && it.tvTypes == null }) return false
        var changedMetadata = false
        val byRepo = current.filter { it.isOnline && it.tvTypes == null && it.repositoryUrl != null }
            .groupBy { it.repositoryUrl!! }
        for ((repoUrl, plugins) in byRepo) {
            val repo = RepositoryManager.getRepositories().firstOrNull { it.url == repoUrl } ?: continue
            val available = RepositoryManager.getRepoPlugins(repo) ?: continue
            val lookup = available.associateBy { it.plugin.internalName.lowercase() }
            for (data in plugins) {
                val remote = lookup[data.internalName.lowercase()]
                val updated = data.copy(tvTypes = remote?.plugin?.tvTypes.orEmpty())
                record(updated)
                changedMetadata = true
            }
        }
        if (changedMetadata) changed()
        return changedMetadata
    }

    private fun saveInstalled(list: List<PluginData>) = synchronized(this) {
        prefs.edit().putString(PLUGINS_KEY, mapper.writeValueAsString(list)).apply()
    }

    private fun record(data: PluginData) = synchronized(this) {
        saveInstalled(installed().filter { it.internalName != data.internalName } + data)
    }

    /**
     * Restore the previously selected Home extension first, then initialise the
     * remaining installed extensions in parallel. Home requests continue progressively
     * while provider registration completes.
     */
    suspend fun loadAll(): Map<String, Throwable> = coroutineScope {
        Platform.init()
        _initialLoadComplete.value = false

        val all = installed()
        _progress.value = LoadProgress(0, all.size)

        var completed = 0
        val progressLock = Any()
        suspend fun loadOne(data: PluginData): LoadedPlugin? {
            val plugin = runCatching { ensureLoaded(data.internalName, updateProgress = false) }
                .onFailure { failures[data.internalName] = it }
                .getOrNull()
            synchronized(progressLock) {
                completed++
                _progress.value = LoadProgress(completed, all.size)
            }
            return plugin
        }

        // Load the saved Home extension first when its plugin ID is known. If an older
        // profile has no plugin ID, the remaining extensions are loaded concurrently and
        // Home selects the saved provider as soon as it registers.
        // The removed combined-feed preference is treated as no preferred provider.
        val wantedProvider = Settings.lastHomeProvider?.takeUnless { it == "__feed__" }

        val selected = all.firstOrNull {
            it.internalName.equals(Settings.lastHomePlugin, ignoreCase = true)
        } ?: wantedProvider?.takeIf { it.isNotBlank() }?.let { wanted ->
            // Heuristic: find the plugin that owns the saved Home provider by its
            // display name / internal name, so that extension loads first.
            val needle = wanted.lowercase().filter { it.isLetterOrDigit() }
            all.firstOrNull { data ->
                val candidates = listOfNotNull(data.name, data.internalName)
                    .map { it.lowercase().filter { c -> c.isLetterOrDigit() } }
                    .filter { it.isNotBlank() }
                candidates.any { it == needle || it.contains(needle) || needle.contains(it) && it.length >= 3 }
            }
        }
        val preferredProviderNames = buildSet {
            wantedProvider?.takeIf { it.isNotBlank() }?.let { add(it.lowercase()) }
        }
        // A restored extension may point to a file path from another device (for example,
        // an Android path on macOS). Keep it installed, but download it only when selected.
        val pending = all.filterNot { it === selected || it.internalName == selected?.internalName }
            .filter { File(it.filePath).isFile }
            .sortedBy { data ->
                val names = listOfNotNull(data.name, data.internalName).map { it.lowercase() }
                if (names.any { it in preferredProviderNames }) 0 else 1
            }
            .toMutableList()

        fun savedHomeIsAvailable(): Boolean {
            if (wantedProvider.isNullOrBlank()) return false
            val available = Engine.allProviders().filter { it.hasMainPage }
                .map { it.name.lowercase() }.toSet()
            return wantedProvider.lowercase() in available
        }

        fun ownsHome(plugin: LoadedPlugin?): Boolean =
            savedHomeIsAvailable() || plugin?.providers?.any { api ->
                api.hasMainPage &&
                    (wantedProvider.isNullOrBlank() || api.name.equals(wantedProvider, ignoreCase = true))
            } == true

        var homeOwnerFound = savedHomeIsAvailable()

        val selectedJob = selected?.let { data ->
            System.err.println("I/startup-home: loading saved Home extension first: ${data.internalName}")
            async(Dispatchers.Default) { extensionLoadSemaphore.withPermit { loadOne(data) } }
        }

        // If a legacy profile has no saved plugin ID, don't probe installed extensions
        // serially. The remaining extensions are loaded concurrently below; each registry
        // change lets Home resolve the saved provider as soon as its owner registers.

        // The selected Home extension is registered before this point. Do not wait for
        // its network catalogue requests to finish before loading the rest: a slow or
        // unavailable Home endpoint must not hold the entire provider registry hostage.
        // Home renders progressively while the remaining extensions initialise.
        if (!homeOwnerFound) {
            System.err.println("I/startup-home: saved Home provider not registered yet; remaining extensions will load in parallel")
        } else {
            System.err.println("I/startup-home: selected Home provider registered; loading remaining extensions in parallel with Home")
        }

        // Others load concurrently with the selected extension so one slow plugin can
        // never hold the rest of the registry (or the Home feed) hostage.
        val pendingJobs = pending.map { data -> async(Dispatchers.Default) { extensionLoadSemaphore.withPermit { loadOne(data) } } }
        selectedJob?.let { homeOwnerFound = ownsHome(it.await()) }
        pendingJobs.awaitAll()

        _progress.value = LoadProgress(all.size, all.size)
        changed()
        failures
    }

    /**
     * Initialise one installed extension on demand. The mutex is per extension, so rapid
     * repeated selection shares one load and switching back reuses its live instance.
     */
    suspend fun ensureLoaded(internalName: String, updateProgress: Boolean = true): LoadedPlugin {
        val mutex = loadLocks.computeIfAbsent(internalName) { Mutex() }
        mutex.lock()
        try {
            loaded.values.firstOrNull { it.data.internalName.equals(internalName, true) }?.let { return it }
            val data = installed().firstOrNull { it.internalName.equals(internalName, true) }
                ?: error("Extension is not installed: $internalName")
            if (updateProgress) _progress.value = LoadProgress(0, 1)
            report(ExtensionLoadStatus(data.internalName, data.name ?: data.internalName, "Loading"))
            try {
                val file = File(data.filePath)
                val (resolvedFile, resolvedData) = if (file.isFile) file to data else redownload(data)
                val plugin = loadPlugin(resolvedFile, resolvedData).getOrThrow()
                failures.remove(internalName)
                report(ExtensionLoadStatus(internalName, data.name ?: internalName, "Loaded",
                    "${plugin.providers.size} provider(s)"))
                changed()
                return plugin
            } catch (failure: Throwable) {
                failures[internalName] = failure
                report(ExtensionLoadStatus(internalName, data.name ?: internalName, "Failed",
                    "${failure.javaClass.simpleName}: ${failure.message ?: "No error message"}"))
                throw failure
            } finally {
                if (updateProgress) _progress.value = LoadProgress(1, 1)
            }
        } finally {
            mutex.unlock()
        }
    }

    /** Called by desktop startup after extension registration and Stremio add-on restore. */
    fun completeInitialLoad() {
        _initialLoadComplete.value = true
        changed()
    }

    /** Port of upstream PluginManager.loadPlugin (app/.../plugins/PluginManager.kt). */
    fun loadPlugin(file: File, data: PluginData): Result<LoadedPlugin> = runCatching {
        loaded[file.absolutePath]?.let { return@runCatching it }

        // .jar = cross-platform build, already JVM bytecode. .cs3 = Dalvik, translate first.
        val translationStarted = System.nanoTime()
        val jar = if (file.extension == "jar") file else DexTranslator.translate(file)
        if (file.extension != "jar") {
            System.err.println("I/plugins: ${file.name} translation ${(System.nanoTime() - translationStarted) / 1_000_000} ms")
        }
        val loader = PluginClassLoader(jar, file)
        try {
            val manifest = loader.getResourceAsStream("manifest.json")?.use {
                mapper.readValue<BasePlugin.Manifest>(it.readBytes())
            } ?: BasePlugin.Manifest().apply {
                name = data.name ?: data.internalName
                version = data.version
                pluginClassName = loader.findAnnotatedPluginClass()
            }
            val className = manifest.pluginClassName ?: error("No plugin class found in ${file.name}")

            val instance = loader.loadClass(className).getDeclaredConstructor().newInstance() as BasePlugin
            instance.filename = file.absolutePath
            // Files packed under assets/ in the extension (read through resources.assets, as on Android).
            android.content.res.AssetManager.register(file)
            (instance as? Plugin)?.let { if (manifest.requiresResources || it.resources == null) it.resources = Resources(android.content.res.AssetManager(file)) }

            val registrationStarted = System.nanoTime()
            synchronized(registerLock) {
                if (instance is Plugin) instance.load(Platform.context) else instance.load()
            }
            System.err.println("I/plugins: ${file.name} registration ${(System.nanoTime() - registrationStarted) / 1_000_000} ms")

            LoadedPlugin(data.copy(version = manifest.version ?: data.version), manifest, instance, loader).also {
                loaded[file.absolutePath] = it
                failures.remove(data.internalName)
                changed()
            }
        } catch (failure: Throwable) {
            // A plugin can register some providers before its load() throws. Roll those
            // registrations back so failed installs cannot leave ghost Home sources.
            val owner = file.absolutePath
            APIHolder.apis.filter { it.sourcePlugin == owner }.forEach { APIHolder.removePluginMapping(it) }
            APIHolder.allProviders.withLock { APIHolder.allProviders.removeAll { it.sourcePlugin == owner } }
            extractorApis.withLock { extractorApis.removeAll { it.sourcePlugin == owner } }
            com.lagradost.cloudstream3.actions.VideoClickActionHolder.removeFrom(owner)
            android.content.res.AssetManager.unregister(file)
            runCatching { loader.close() }
            throw failure
        }
    }.onFailure {
        failures[data.internalName] = it
        System.err.println("Failed to load ${file.name}: $it")
    }

    /** For the official PluginManager.downloadPlugin: extensions that install other extensions. */
    suspend fun installFile(url: String, hash: String?, internalName: String, target: File, repositoryUrl: String?, load: Boolean): Boolean =
        runCatching {
            unloadPlugin(target.absolutePath)
            RepositoryManager.download(url, target, hash)
            val previous = installed().find { it.internalName == internalName }
            val data = PluginData(internalName, url, true, target.absolutePath, previous?.version ?: 0, repositoryUrl ?: previous?.repositoryUrl, previous?.name ?: internalName, previous?.tvTypes)
            record(data)
            if (load) loadPlugin(target, data).getOrThrow()
            changed()
        }.isSuccess

    /** For the official PluginManager.deletePlugin. */
    fun deleteFile(file: File): Boolean {
        unloadPlugin(file.absolutePath)
        saveInstalled(installed().filter { File(it.filePath).absolutePath != file.absolutePath })
        val ok = file.delete() || !file.exists()
        changed()
        return ok
    }

    /** Port of upstream unloadPlugin: removes everything the plugin registered. */
    fun unloadPlugin(absolutePath: String) {
        val plugin = loaded.remove(absolutePath) ?: return
        runCatching { plugin.instance.beforeUnload() }
        val owner = plugin.instance.filename
        APIHolder.apis.filter { it.sourcePlugin == owner }.forEach { APIHolder.removePluginMapping(it) }
        APIHolder.allProviders.withLock { APIHolder.allProviders.removeAll { it.sourcePlugin == owner } }
        extractorApis.withLock { extractorApis.removeAll { it.sourcePlugin == owner } }
        com.lagradost.cloudstream3.actions.VideoClickActionHolder.removeFrom(owner)
        runCatching { plugin.loader.close() }
        android.content.res.AssetManager.unregister(java.io.File(absolutePath))
        changed()
    }

    /**
     * The file of an installed extension that isn't on this computer (a restored backup, perhaps from a phone):
     * from its repository's current list (the native .jar when there is one), else from the address it was
     * installed from. Returns the file and the updated record.
     */
    private suspend fun redownload(data: PluginData): Pair<File, PluginData> {
        val repo = RepositoryManager.getRepositories().firstOrNull { it.url == data.repositoryUrl }
        val w = repo?.let { r -> runCatching { RepositoryManager.getRepoPlugins(r) }.getOrNull()?.firstOrNull { it.plugin.internalName == data.internalName } }
        if (w != null) {
            val p = w.plugin
            val useJar = p.jarUrl != null
            val file = RepositoryManager.pluginPath(p.internalName, w.repositoryData.url, if (useJar) "jar" else "cs3")
            if (useJar) RepositoryManager.download(p.jarUrl!!, file, p.jarHash) else RepositoryManager.download(p.url, file, p.fileHash)
            val fresh = PluginData(p.internalName, p.url, true, file.absolutePath, p.version, w.repositoryData.url, p.name, p.tvTypes)
            record(fresh)
            return file to fresh
        }
        val url = data.url ?: throw IllegalStateException(if (repo == null) "its repository isn't added" else "${repo.name} no longer lists it")
        val file = RepositoryManager.pluginPath(data.internalName, data.repositoryUrl ?: "restored", "cs3")
        RepositoryManager.download(url, file, null)
        val moved = data.copy(filePath = file.absolutePath)
        record(moved)
        return file to moved
    }

    /** The "Reinstall" button: downloads [internalName] again (as after a restore) and loads it. */
    suspend fun reinstall(internalName: String): Result<Unit> = runCatching {
        val data = installed().first { it.internalName == internalName }
        unloadPlugin(File(data.filePath).absolutePath)
        File(data.filePath).delete()
        val (file, fresh) = redownload(data)
        failures.remove(internalName)
        loadPlugin(file, fresh).getOrThrow()
        changed()
    }

    /** Downloads, validates and loads an extension before publishing it as installed.
     * If an update fails, restore the previous file and installed record instead of leaving
     * a broken "Installed" entry that blocks the Install button.
     */
    suspend fun install(wrapper: PluginWrapper): Result<LoadedPlugin> = runCatching {
        val p = wrapper.plugin
        require(p.status != 0) { "This repository marks the extension as unavailable" }
        val useJar = p.jarUrl != null
        val target = RepositoryManager.pluginPath(p.internalName, wrapper.repositoryData.url, if (useJar) "jar" else "cs3")
        val previous = installed().firstOrNull { it.internalName == p.internalName }
        val previousFile = previous?.let { File(it.filePath) }
        val filesToBackup = listOfNotNull(previousFile, target).distinctBy { it.absolutePath }.filter { it.exists() }
        val backups = linkedMapOf<File, File>()
        try {
            filesToBackup.forEach { original ->
                val backup = File.createTempFile("plugin-backup-", ".${original.extension}", Platform.context.getCacheDir())
                original.copyTo(backup, overwrite = true)
                backups[original] = backup
            }

            previous?.let {
                unloadPlugin(File(it.filePath).absolutePath)
                saveInstalled(installed().filterNot { saved -> saved.internalName == p.internalName })
            }

            val file = if (useJar) RepositoryManager.download(p.jarUrl!!, target, p.jarHash)
                else RepositoryManager.download(p.url, target, p.fileHash)
            val data = PluginData(p.internalName, p.url, true, file.absolutePath, p.version, wrapper.repositoryData.url, p.name, p.tvTypes)
            val loadedPlugin = loadPlugin(file, data).getOrThrow()
            // loadPlugin resolves the extension's manifest version. Persist that actual
            // installed version so the repository's Update badge clears after a successful
            // update even when its catalogue version differs from manifest.json.
            record(loadedPlugin.data)
            changed() // The installed record is committed after load; notify screens now.
            if (previousFile != null && previousFile.absolutePath != target.absolutePath) {
                check(previousFile.delete() || !previousFile.exists()) { "The previous extension file could not be removed" }
            }
            loadedPlugin
        } catch (failure: Throwable) {
            unloadPlugin(target.absolutePath)
            target.delete()
            backups.forEach { (original, backup) ->
                original.parentFile?.mkdirs()
                backup.copyTo(original, overwrite = true)
            }
            if (previous != null) {
                record(previous)
                previousFile?.takeIf { it.exists() }?.let { oldFile ->
                    runCatching { loadPlugin(oldFile, previous).getOrThrow() }
                        .exceptionOrNull()?.let(failure::addSuppressed)
                }
            } else {
                saveInstalled(installed().filterNot { it.internalName == p.internalName })
            }
            throw failure
        } finally {
            backups.values.forEach { it.delete() }
        }
    }

    /** Installs a local .cs3 or .jar, like dropping a file into the Android "local plugins" folder. */
    fun sideload(source: File): Result<LoadedPlugin> = runCatching {
        require(source.extension in setOf("cs3", "jar")) { "Expected a .cs3 or .jar file" }
        val target = File(RepositoryManager.extensionsDir, "local/${source.name}")
        target.parentFile.mkdirs()
        // Unload first: Windows can't overwrite a file a class loader still has open.
        unloadPlugin(target.absolutePath)
        source.copyTo(target, overwrite = true)
        val data = PluginData(source.nameWithoutExtension, null, false, target.absolutePath, 0, null, source.nameWithoutExtension)
        record(data)
        loadPlugin(target, data).getOrThrow()
    }

    fun uninstall(internalName: String) {
        // Never report a successful no-op to the Extensions page. A missing record is
        // an actionable failure and must be surfaced to the user.
        val data = installed().find { it.internalName == internalName }
            ?: error("Extension is not registered as installed: $internalName")
        val file = File(data.filePath)
        unloadPlugin(file.absolutePath)
        if (!file.delete() && file.exists()) {
            // Keep the installed record truthful if the OS refuses to remove the file.
            runCatching { loadPlugin(file, data).getOrThrow() }
            error("Could not remove extension file: ${file.absolutePath}")
        }
        saveInstalled(installed().filter { it.internalName != internalName })
        failures.remove(internalName)
        // Notify every screen after the persisted installed list has changed.
        changed()
    }

    /**
     * After a restore (or with "Install new extensions automatically" on): downloads installed extensions whose
     * file is missing, and with [includeNew] every extension of the added repositories that isn't installed yet
     * (not broken ones, not adult ones unless allowed, only the chosen languages). Returns their names.
     */
    suspend fun installMissing(includeNew: Boolean): List<String> {
        val have = installed().associateBy { it.internalName }
        val done = mutableListOf<String>()
        val langs = Settings.extensionLanguages
        for (repo in RepositoryManager.getRepositories()) {
            val available = RepositoryManager.getRepoPlugins(repo) ?: continue
            for (w in available) {
                val p = w.plugin
                val local = have[p.internalName]
                val missingFile = local != null && !File(local.filePath).exists()
                val wanted = local == null && includeNew && p.status != 0 &&
                    (p.tvTypes.orEmpty().none { it.equals("NSFW", true) } || ContentFilter.nsfwAllowed) &&
                    (langs.isEmpty() || p.language == null || p.language!!.lowercase() in langs)
                if (missingFile) {
                    runCatching { redownload(local!!) }.onSuccess { done += p.name }
                } else if (wanted) {
                    val useJar = p.jarUrl != null
                    val target = RepositoryManager.pluginPath(p.internalName, w.repositoryData.url, if (useJar) "jar" else "cs3")
                    runCatching {
                        if (useJar) RepositoryManager.download(p.jarUrl!!, target, p.jarHash)
                        else RepositoryManager.download(p.url, target, p.fileHash)
                        record(PluginData(p.internalName, p.url, true, target.absolutePath, p.version, w.repositoryData.url, p.name, p.tvTypes))
                        changed()
                    }.onSuccess { done += p.name }
                }
            }
        }
        return done
    }

    /** Returns the plugins whose repository advertises a higher version, and installs them. */
    suspend fun updateAll(): List<String> {
        val byRepo = installed().filter { it.isOnline && it.repositoryUrl != null }.groupBy { it.repositoryUrl!! }
        val updated = mutableListOf<String>()
        for ((repoUrl, plugins) in byRepo) {
            val repoData = RepositoryManager.getRepositories().find { it.url == repoUrl } ?: continue
            val available = RepositoryManager.getRepoPlugins(repoData) ?: continue
            for (local in plugins) {
                val remote = available.find { it.plugin.internalName == local.internalName } ?: continue
                if (remote.plugin.version <= local.version) continue
                val isLoaded = loaded.values.any { it.data.internalName.equals(local.internalName, true) }
                if (isLoaded) {
                    if (install(remote).isSuccess) updated += local.internalName
                } else {
                    runCatching {
                        val p = remote.plugin
                        val useJar = p.jarUrl != null
                        val target = RepositoryManager.pluginPath(p.internalName, remote.repositoryData.url, if (useJar) "jar" else "cs3")
                        if (useJar) RepositoryManager.download(p.jarUrl!!, target, p.jarHash)
                        else RepositoryManager.download(p.url, target, p.fileHash)
                        record(PluginData(p.internalName, p.url, true, target.absolutePath, p.version, remote.repositoryData.url, p.name, p.tvTypes))
                        if (local.filePath != target.absolutePath) File(local.filePath).delete()
                        changed()
                        updated += local.internalName
                    }.onFailure { System.err.println("W/plugins: background update failed for ${local.internalName}: $it") }
                }
            }
        }
        return updated
    }
}
