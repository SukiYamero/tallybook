# Android release

## Signing keys

With Play App Signing, Google holds the app signing key and re-signs what users download. Ours is only the upload key, which can be reset from Play Console if it is lost.

## Create the upload keystore (once)

Keep it outside the repo. In PowerShell:

```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\.keystores" | Out-Null
```

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v -storetype PKCS12 -keystore "$env:USERPROFILE\.keystores\tallybook-upload.jks" -alias tallybook-upload -keyalg RSA -keysize 4096 -validity 10000
```

keytool prompts for the password and the certificate owner details. Never pass the password on the command line.

If `$env:JAVA_HOME` is empty or has no `bin\keytool.exe`, use the one bundled with Android Studio, `C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe`, or find one with:

```powershell
Get-ChildItem "C:\Program Files" -Recurse -Filter keytool.exe -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName
```

Back up `tallybook-upload.jks` and its password in a password manager.

## `keystore.properties`

Create it at the repo root. It is git-ignored; never commit it.

```properties
storeFile=C:/Users/<you>/.keystores/tallybook-upload.jks
storePassword=<password>
keyAlias=tallybook-upload
keyPassword=<password>
```

Use forward slashes in the path. PKCS12 uses the same password for the store and the key. A backslash is an escape character in this file, so write one in the password as `\\`.

Without this file the release build still works, but the output is unsigned.

## Build

1. Raise `versionCode` in `androidApp/build.gradle.kts`. Every upload needs a higher one.
2. Run `./gradlew :androidApp:clean :shared:clean :androidApp:bundleRelease`. Without the clean, a deleted Compose resource can stay in the bundle.
3. Upload `androidApp/build/outputs/bundle/release/androidApp-release.aab`.
4. Keep `androidApp/build/outputs/mapping/release/mapping.txt` with that version: exact line numbers in its crash reports need it.

## Google sign-in

In the Google Cloud project that owns the web client (`tallybook.google.webClientId` in `gradle.properties`), create one Android OAuth client with package `com.kurobello.tallybook` for each of these SHA-1 fingerprints, or sign-in fails:

- The Play app signing key, shown in Play Console under App integrity. Store installs are signed with it.
- The upload key, for release builds installed directly:

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -list -v -keystore "$env:USERPROFILE\.keystores\tallybook-upload.jks" -alias tallybook-upload
```

## Permanent choices

The `applicationId`, `com.kurobello.tallybook`, cannot change after the first upload. The visible app name can.
