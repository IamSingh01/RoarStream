package com.lagradost.cloudstream3.linux

import java.util.Properties

/**
 * Google Drive sign-in client credentials supplied by the RoarStream build or local developer environment.
 * Legacy property, environment and resource names remain readable so existing developer setups keep working.
 */
object CloudConfig {
    private val built: Properties by lazy {
        Properties().apply {
            val stream = CloudConfig::class.java.getResourceAsStream("/roarstream-cloud.properties")
                ?: CloudConfig::class.java.getResourceAsStream("/stream-goat-cloud.properties")
            stream?.use { load(it) }
        }
    }

    fun value(name: String): String =
        System.getProperty("roarstream." + name.lowercase())?.takeIf { it.isNotBlank() }
            ?: System.getenv("ROARSTREAM_$name")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("streamgoat." + name.lowercase())?.takeIf { it.isNotBlank() }
            ?: System.getenv("STREAMGOAT_$name")?.takeIf { it.isNotBlank() }
            ?: built.getProperty(name).orEmpty()
}
