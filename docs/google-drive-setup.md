# Google Drive backup: setting up Google sign-in

RoarStream backs up to the user's own Google Drive, in a **RoarStream backups** folder using the
`https://www.googleapis.com/auth/drive.file` scope. The app can access only the files it creates itself.
Existing backup files and folders from earlier builds are discovered and migrated to the RoarStream names on the
next successful sync; their contents are retained.

Sign-in uses Google's device authorization flow: RoarStream shows a code, and the user enters it at
<https://google.com/device>.

## 1. Google Cloud project

1. Open <https://console.cloud.google.com/> and sign in with the Google account that will own the project.
2. Create a Google Cloud project named **RoarStream**.
3. Open **APIs & Services → Library**, find **Google Drive API**, and enable it.

## 2. OAuth consent screen

1. Open **Google Auth Platform** (or **APIs & Services → OAuth consent screen**) and start setup.
2. Set the app name to **RoarStream** and provide a support email.
3. Choose the audience that matches your distribution, then provide a contact email.
4. Under **Data Access**, add `.../auth/drive.file`. This scope lets the app manage only files it creates.
5. Publish the app when ready for general use. While in testing mode, only listed test users can sign in.

## 3. OAuth client

1. Open **Clients → Create client**.
2. Choose **TVs and Limited Input devices** and name the client **RoarStream**.
3. Copy the Client ID and Client secret.

The installed app needs these values to complete Google device sign-in. Keep them in GitHub Actions secrets rather than committing them to source.

## 4. GitHub Actions secrets

In the repository, open **Settings → Secrets and variables → Actions** and add:

| Secret | Value |
| --- | --- |
| `GOOGLE_CLIENT_ID` | OAuth client ID |
| `GOOGLE_CLIENT_SECRET` | OAuth client secret |

The next build includes Google Drive backup. Builds without these secrets show that Google sign-in is not configured.

For local builds, set the same environment variables before running Gradle.

## 5. What users see

Open **Settings → Storage → Google Drive backup → Sign in with Google**. Enter the displayed code at
<https://google.com/device>. Sign-in alone does not upload anything. Use **Back up now** to sync portable app
settings, profiles, extension configuration, repositories, source order, library and other supported content.

Use **Restore** to select a backup from Drive. Restore replaces portable settings and content on this installation;
credentials, caches and device-specific runtime state remain local. Missing repository extensions are downloaded
again. Sideloaded extension binaries are not embedded in the backup.

To migrate existing backups, sign in with the same Google account and choose **Back up now**. Existing legacy
backup files are imported into the shared RoarStream backup, and the old files are moved to Drive trash rather than
being permanently deleted.


## Privacy and network destinations

RoarStream does not need a developer account to use Google Drive backup. OAuth sign-in, token refresh/revocation,
and Drive file operations are sent to Google endpoints. Backup contents are stored in the signed-in user's Drive.
The app requests the `drive.file` scope and works with its own backup files, not the user's general Drive contents.

New backup uploads contain only the backup filename, parent folder reference, and backup document. They do not
publish a computer hostname, stable device identifier, or app version as Drive appProperties. Older backup files
may still contain those legacy metadata fields; they are read only to identify/migrate older per-device backups.

RoarStream's local diagnostic log stays on the computer unless the user deliberately shares it. Provider and
extension requests go to the URLs configured by the user or supplied by the selected extension; playback requests
go to the selected media host. Those services can see the network requests needed to provide their content.
Google, extension repositories, subtitle services, YouTube/NewPipe, and media hosts are third parties, not RoarStream
developer servers.

The app's Google OAuth client ID identifies the OAuth application to Google. Google may provide the OAuth project
owner with aggregate or security-related OAuth usage information under Google's developer-console policies. This
is separate from RoarStream uploading the user's backup or account details to that owner.


## macOS credential protection

On macOS, Google OAuth access and refresh tokens are stored in the user's **macOS Keychain** under the
`com.aman.roarstream.google-drive` service. Tokens are not written to RoarStream's SharedPreferences after
migration. The access-token expiry timestamp and the account display email remain in local app preferences;
neither is a credential.

When upgrading from a build that stored tokens in app preferences, RoarStream migrates each token to Keychain
and removes its old preference only after Keychain confirms the write. Signing out deletes the Keychain items and
revokes the refresh token with Google. If Keychain is unavailable or the write fails, the app reports the error
rather than silently storing the token in plaintext preferences.

Non-macOS development/test runs use the existing preferences backend; the distributed app is the macOS build.
