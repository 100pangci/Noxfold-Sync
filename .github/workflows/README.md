# CI / Workflows

| Workflow | Trigger | Purpose |
|---|---|---|
| `build-app.yaml` | push to `main`, PRs, manual | Debug build (`lintDebug`, `assembleDebug`, `testDebugUnitTest`) signed with the public debug keystore. Use it to grab an installable debug APK from the artifacts. |
| `build-signed-release.yaml` | push to `main`, manual | Release build + signing. Produces installable, signed release APKs on every push to `main`. |
| `release-app.yaml` | push to `main` with explicit release subject, push tag `v*`, manual | Full release pipeline: build → sign → attest → upload APKs. Explicit stable release commits publish automatically; existing tag/manual runs create drafts, including RC tags. |
| `common-build.yaml` | reusable | Build/lint helper (`buildNative` + `lint*` + `assemble*`), with Gradle/Go/SDK/native-libs caching. |
| `common-sign.yaml` | reusable | APK signing helper. |
| `update-syncthing-submodule.yaml` | weekly, manual | Follows stable Syncthing releases only; commits the version bump, tags it and dispatches the release workflow. |
| `update-go-version.yaml` | monthly, manual | Bumps the pinned Go toolchain version and opens a PR. |
| `lock-threads.yml`, `recycle-runs.yml`, `copilot-setup-steps.yml` | inherited | Upstream-only housekeeping; they no-op outside the original repository. |

## Signing

The [signing workflow](common-sign.yaml) distinguishes stable and temporary builds. The [automatic stable release](release-app.yaml) checks for both signing secrets before building.

1. **Preferred (stable signature):** add these repository secrets
   * `SIGNING_KEYSTORE_JKS_BASE64` – base64 of a JKS keystore containing an alias named `Syncthing-Fork`
   * `SIGNING_PASSWORD` – keystore & key password

   Create a keystore locally with:
   ```bash
   keytool -genkeypair -v -keystore signing-keystore.jks -storetype JKS \
     -storepass <password> -keypass <password> -alias Syncthing-Fork \
     -keyalg RSA -keysize 2048 -validity 10950 \
     -dname "CN=Syncthing-Fork, OU=Syncthing-Fork, O=Syncthing-Fork, C=US"
   base64 -w0 signing-keystore.jks   # paste into the secret
   ```

2. **Temporary CI builds** can use an ephemeral keystore when signing secrets are unavailable. This key changes between runs. Test such APKs on a separate device or profile. The automatic stable publication path rejects missing secrets.

## Releasing

### Explicit automatic stable publication

1. Update `version-name` and `version-code` in `gradle/libs.versions.toml` and the bilingual release notes in `app/src/main/play/release-notes/en-US/default.txt`.
2. Push a commit to `main` with the exact subject `release: publish vX.Y.Z.B` (for example `release: publish v2.1.7.2`). The same commit is built, signed and attested; the workflow validates version metadata and requires the stable signing secrets.
3. After APKs are built and signed, the workflow creates the matching tag, uploads the APKs to a draft, then publishes it. Existing published releases and tags pointing to a different commit are never overwritten. Ordinary commits do not publish anything.

This path works through the GitHub API or web editor without a local environment or PAT. A failed run can be retried from Actions; inspect any existing draft or tag before retrying. Do not use the release subject for experimental changes.

### Traditional tag-based draft

```bash
# 1. Bump version in gradle/libs.versions.toml (version-name / version-code must match)
# 2. Tag and push
git tag v2.1.4.0 && git push origin v2.1.4.0
# 3. "Release App" workflow runs; a draft release with the signed APKs appears
```
