# Verifying a release

There are two levels of checking. The **easy check** runs on your phone with
a small helper app and is enough for most people; it comes first. The **full
check** runs on a computer, is more thorough, and is for those who want to
trust only GitHub Actions.

The release APK **is signed — but not by GitHub**. The GitHub build produces
an *unsigned* APK that is published as a run artifact. A separate secure
machine — outside of GitHub — signs it, and that signed APK is published as
the release on GitHub.

## Easy check — on your phone (AppVerifier)

[AppVerifier](https://github.com/soupslurpr/AppVerifier) compares the SHA-256
fingerprint of an app's signing certificate against a value you give it
(clipboard) or an internal database. It has two relevant modes, matching the
two moments around an installation:

- **Verify APK file** — checks a downloaded `.apk` *before* you install it.
- **App list** — checks any app that is *already installed*.

The fingerprint to compare against is the **"APK signing cert SHA-256"**
value in the release notes. Paste it into AppVerifier and verify:

1. **Before installing** (if you downloaded the APK yourself): in AppVerifier
   choose **Verify APK file**, pick the APK. It must report success. Then
   install it (file manager, Obtainium, or `adb install`).
2. **After installing** (any path — including Obtainium, which installs on
   its own): in AppVerifier find **Volt Check** in the app list and verify.
   A match means the app on your phone is signed by the recorded key — i.e.
   the install path did not substitute a differently-signed app.

Doing both steps checks the file's certificate *and* the install path. Doing
only step 2 is still a meaningful check: it proves what is installed matches
the recorded key.

Limit, stated plainly: AppVerifier compares the **signing certificate's**
SHA-256, not the APK's file hash. The signing certificate is tied to the
private key and is **the same across every release** that uses that key — so
one published fingerprint verifies any current or future build, with no
per-release value. But that is also its boundary: it proves
the app was signed by the recorded *key*, it does not prove the app is the
specific one the GitHub build produced. Two different APKs signed with the same
key carry the same certificate SHA. So the easy check catches a **wrong key**
(a different, attacker-controlled key) but not **same-key tampering** (a
modified app re-signed with the genuine key — which would require the private
key itself, held only on the secure signing machine). The full check is what
ties a specific release to its build and commit in GitHub.

## What you are actually checking

Trusting an app is three separate questions. Conflating them is the most
common mistake, so they are kept distinct here:

1. **Is the APK file genuine?** — Is the byte string you hold the one the
   GitHub build produced?
2. **Was it signed by the recorded key?** — Is the file signed by the
   signing certificate recorded in the release notes?
3. **Did the installation preserve it?** — Is what's *installed* on the
   phone still signed by the recorded key, or did the install path
   (file manager, Obtainium, `adb install`) substitute an app signed by a
   different key?

The **easy check** above answers questions 2 and 3 at the *certificate*
level — "signed by the recorded key, and still that key after install." The
**full check** below answers question 1 at the *byte* level, tying a specific
release to the specific build. Question 3 is the one people forget: a
tampered install path undoes everything, so an install-path check is
meaningful even when the file check was done elsewhere.

## The trust model

**You rely on GitHub Actions only** — the runner that built the unsigned APK
and the artifact storage that served it. You download the unsigned artifact
and **compute its SHA-256 yourself**; that is the *actual* value. You compare
it against the *expected* value in the release notes. The release notes are
published by the maintainer, but they only supply the expected value — the
actual value comes from the artifact bytes, which the maintainer cannot alter
(they live in GitHub's storage, produced by the runner). So the only actor
who could make the two differ is one who controls the GitHub Actions runner.
If you do not trust GitHub Actions either, build the app from the release
commit ([Install from source](README.md#install-from-source)).

## Full check — on a computer

**Time limit: ~90 days.** GitHub deletes a run's artifacts (including the
unsigned APK) and run log after 90 days, so step 1's download fails once the
window has passed. If you are past it, the full check can no longer be run —
the easy check (above) still works, since it relies only on the release notes.

Substitute the values from the release notes. Replace `<signed-apk>.apk`
with the APK you downloaded from the release page.

```bash
# 1. Fetch the unsigned APK that the GitHub build produced.
#    <run-id> is the number in the Actions run URL from the release notes.
mkdir verify
gh run download <run-id> --repo jcmuel/volt-check --name app-release-unsigned --dir verify

# 2. The fetched bytes must match the recorded SHA-256.
sha256sum verify/app-release-unsigned.apk
#    Must equal "unsigned APK SHA-256" in the release notes (case-insensitive
#    hex comparison).

# 3. The signed APK's payload must be byte-identical to the unsigned APK's.
#    The v3 signature lives in the APK Signing Block, which is not a zip
#    entry — unzip ignores it. No v1/v2 signature artifacts are written into
#    the zip, so diffing the extracted trees is a complete payload comparison.
mkdir verify/u verify/s
unzip -q verify/app-release-unsigned.apk -d verify/u
unzip -q <signed-apk>.apk -d verify/s
diff -r verify/u verify/s
#    Must print nothing.

# 4. The signed APK must carry a signature by the recorded certificate.
apksigner verify --print-certs <signed-apk>.apk
#    "Signer #1 certificate SHA-256 digest" must equal "APK signing cert
#    SHA-256" in the release notes (case-insensitive hex comparison).

# 5. (Optional) Overall SHA-256 of the signed APK.
sha256sum <signed-apk>.apk
#    Must equal "signed APK SHA-256" in the release notes (case-insensitive
#    hex comparison).
```

If all steps match, the signed APK contains exactly the payload that GitHub
Actions built from the release commit, signed by the certificate the release
names. To close question 3 for this path, install *this exact file*
(e.g. `adb install <signed-apk>.apk`) and re-run the AppVerifier check on the
installed app.

## Prerequisites

- [AppVerifier](https://github.com/soupslurpr/AppVerifier) for the easy
  check.
- [GitHub CLI](https://cli.github.com/) (`gh`) and any GitHub account
  (`gh auth login` once) for the full check. The Actions artifact download
  endpoint requires authentication for **all** repositories, public included.
  No special scopes or membership needed.
- [`apksigner`](https://developer.android.com/tools/apksigner) from the
  Android SDK build-tools (any version ≥ 30) for the full check. No full SDK
  needed: download the [command-line
  tools](https://developer.android.com/studio#command-line-tools-only), run
  `sdkmanager "build-tools;36.0.0"`, use
  `android_sdk/build-tools/36.0.0/apksigner`.
- `sha256sum` (`shasum -a 256` on macOS), `unzip`, `diff` for the full check.
