# Building and publishing FossSlack

The [Android workflow](../.github/workflows/ci.yml) runs on pull requests and pushes to main. It tests and builds the app on JDK 17, runs instrumentation tests on an API 34 AOSP emulator, and rehearses publishing with disposable keys. **FossSlack-debug** is a downloadable Actions artifact for testing. Its package ID ends in `.debug` and it can coexist with the release app.

Only version tags publish releases. Every new `vX.Y.Z` tag publishes a regular GitHub release marked **Latest** and updates the signed F-Droid repository. [The release workflow](../.github/workflows/release.yml) runs the same checks, then downloads the tested unsigned release APK into a fresh signing job. No Gradle task or emulator receives the release secrets. The workflow never commits changes, rewrites tags or pushes a Pages branch.

## Set up the publisher once

1. Enable **Settings → Pages → Source → GitHub Actions**. Allow deployments to the `github-pages` environment from `main` and version tags matching `v*`.
2. Create a GitHub Actions environment named `release`. Restrict it to trusted `v*` tags and `main`, and protect the tags from untrusted writers. Require a reviewer if appropriate. Only grant release approval to a revision you have reviewed.
3. Create two different PKCS12 signing keys on a trusted machine outside this checkout. Keep encrypted backups of both files and their passwords. Losing the app key prevents in-place updates. Changing the repository key breaks the fingerprint that users trust.

```sh
umask 077
keytool -genkeypair -storetype PKCS12 -keystore app.p12 -alias app \
  -keyalg RSA -keysize 4096 -validity 12000 -dname "CN=FossSlack Android"
keytool -genkeypair -storetype PKCS12 -keystore repo.p12 -alias repo \
  -keyalg RSA -keysize 4096 -validity 12000 -dname "CN=FossSlack F-Droid"
```

Choose separate, strong passwords at the prompts. Each key uses its own store password. Under **Settings → Environments → release**, add these four secrets. Use single-line Base64 for the two files. Base64 is reversible and must be kept private. The following commands use GitHub CLI on Linux and read passwords interactively.

```sh
base64 -w0 app.p12 | gh secret set APK_KEYSTORE_BASE64 --env release --repo T-vK/FossSlack
base64 -w0 repo.p12 | gh secret set FDROID_KEYSTORE_BASE64 --env release --repo T-vK/FossSlack
gh secret set APK_PASSWORD --env release --repo T-vK/FossSlack
gh secret set FDROID_PASSWORD --env release --repo T-vK/FossSlack
```

## Publish

Write user-facing changes in `metadata/en-US/changelogs/<versionCode>.txt`, one item per line. The publisher uses this file for F-Droid and GitHub. Each release starts with a **Download APK** button and a plain text link. Both point directly to that version’s signed APK, even after the next release. The notes also link to F-Droid, the checksum and the full source changes.

Set `versionName` in [version.properties](../version.properties) to a stable `X.Y.Z` and increase the positive integer `versionCode` for every release. Once those changes are committed and tested on main, tag that commit. For the first version, these commands use a lightweight tag and create no commits.

```sh
git tag v0.1.0
git push origin refs/tags/v0.1.0
```

The workflow compares the tag, version file, package name and APK version. It verifies the signature and checks that the signing certificate is unchanged and the version code increases relative to the most recent published GitHub release. The signed release APK and `SHA256SUMS` go to GitHub Releases. The custom repository indexes that same APK and the previous release, if present. The publisher verifies the signed `entry.jar`, its index digest and the indexed APKs before deploying.

After a successful deployment, the [Pages site](https://t-vk.github.io/FossSlack/fdroid/) has the fingerprint-bearing URL for the custom repository. Verify the SHA-256 fingerprint independently with `keytool -list -v -keystore repo.p12 -alias repo` before sharing the URL. The base repository URL is `https://t-vk.github.io/FossSlack/fdroid/repo`. This is independent of the official F-Droid catalog.

If the GitHub release exists but Pages deployment fails, rerun the failed deployment job or run **Release and update F-Droid → Run workflow** on main. A manual run indexes only the latest published release, without generating a new APK, release or tag. It refuses to publish an empty repository.

## Verify the pipeline locally

From the checkout on Linux with JDK 17, Python 3.12 and Android SDK build-tools 35.0.0, use a temporary virtual environment. The smoke test signs the release build with two newly generated disposable keys and deletes the temporary publication directory when finished. No Slack account, GitHub token or production keys are used.

```sh
./gradlew :app:assembleRelease
python3 -m unittest discover -s scripts -p 'release_test.py' -v
venv=$(mktemp -d)
python3.12 -m venv "$venv"
"$venv/bin/pip" install --require-hashes -r fdroid/requirements.txt
PATH="$venv/bin:$ANDROID_HOME/build-tools/35.0.0:$PATH" python3 scripts/release_smoke.py
```

When updating the indexer, review [the direct pins](../fdroid/requirements.in), regenerate its Python 3.12 dependency lock on Linux with `uv pip compile --python 3.12 --generate-hashes --no-annotate --no-header fdroid/requirements.in -o fdroid/requirements.txt`, and repeat the rehearsal. Pinning the tested Androguard version avoids modifying installed packages.
