# Releasing the SDKs

All four SDKs and the server move to `1.0.0` together, once each passes its unit and integration tests
([TESTING.md](TESTING.md)). Before that, an SDK can publish release candidates (`1.0.0-rc.1`, `-rc.2`, …) on its own,
from a branch named like `release/rust-sdk-1.0.0-rc.1`. `-SNAPSHOT` versions are never published.

No credentials live in this repository. Each step below names where yours are kept.

## Before any release

1. All CI workflows green on `master`; integration suites run against the sandbox in the last day.
2. Set the version to `1.0.0` in `sdk/java/pom.xml`, `sdk/kotlin/gradle.properties`, `sdk/typescript/package.json`,
   `sdk/rust/Cargo.toml` and the root `package.json`, in one commit: `chore(release): 1.0.0`.
3. Signed tags, one per artifact, on that commit:

   ```bash
   for t in server java-sdk kotlin-sdk ts-sdk rust-sdk; do git tag -s "$t/v1.0.0" -m "$t 1.0.0"; done
   ```

   ```bash
   git tag -v java-sdk/v1.0.0
   ```

4. After publishing, the next commit sets every version to `1.0.1-SNAPSHOT`.

Signatures use the maintainer's key `98E24FB7BBFF7ED258D5EAF1BFA6A9C8FBE45EDA`, published on keyserver.ubuntu.com.

## Maven Central: Java and Kotlin

Published through the [Central Portal](https://central.sonatype.com) with [JReleaser](https://jreleaser.org), which
runs as a Maven and a Gradle plugin; nothing is installed globally.

**Once**

1. Central Portal → Namespaces → add `io.github.kurkik`. Verify it by creating a temporary public repository in the
   `kurkik` GitHub organization, named with the verification key the Portal shows. Delete it after verification.
2. Central Portal → View Account → Generate User Token. Keep both values outside the repository, for example in
   `~/.jreleaser/config.toml` (mode 600):

   ```toml
   JRELEASER_MAVENCENTRAL_USERNAME = "<token username>"
   JRELEASER_MAVENCENTRAL_PASSWORD = "<token password>"
   ```

3. Signing uses your local `gpg` (JReleaser signing mode `COMMAND`); gpg-agent asks for the passphrase.

**Release**

Java, from `sdk/java`:

```bash
./mvnw -Prelease clean deploy -DaltDeploymentRepository=local::file:target/staging-deploy
```

```bash
./mvnw -Prelease jreleaser:deploy -Djreleaser.dry.run=true
```

```bash
./mvnw -Prelease jreleaser:deploy
```

Kotlin, from `sdk/kotlin` (after the Java artifact is on Central, because it depends on it):

```bash
./gradlew clean publish jreleaserDeploy -Djreleaser.dry.run=true
```

```bash
./gradlew clean publish jreleaserDeploy
```

**Check before uploading**

- `target/staging-deploy` (Kotlin: `build/staging-deploy`) holds for each artifact: `.jar`, `-sources.jar`,
  `-javadoc.jar`, `.pom`, each with `.asc`, `.md5` and `.sha1`.
- A signature verifies:

  ```bash
  gpg --verify target/staging-deploy/io/github/kurkik/polar-offline-licenses/1.0.0/polar-offline-licenses-1.0.0.jar.asc
  ```

- The POM has name, description, URL, Apache-2.0 license, developer and SCM.
- The dry run reports no errors.

**Check after**

1. Central Portal → Deployments: the deployment goes `VALIDATED` → `PUBLISHING` → `PUBLISHED`.
2. The files reach the repository, usually within 30 minutes:

   ```bash
   curl -fsI https://repo1.maven.org/maven2/io/github/kurkik/polar-offline-licenses/1.0.0/polar-offline-licenses-1.0.0.pom
   ```

3. Download a jar and its `.asc` from repo1.maven.org and `gpg --verify` them.
4. A new empty project (Maven, Java 17; Gradle, Kotlin 2.2) depends on `1.0.0`, builds, and runs the README's quick
   start.

## npm: TypeScript

**Once**

1. `npm login`, with two-factor authentication on for publishing.
2. The package doesn't exist yet, so the first publish needs a token: create a granular access token on npmjs.com
   limited to publishing, store it as the repository secret `NPM_TOKEN`, and delete it after the first release.
3. After `1.0.0` exists: npmjs.com → the package → Settings → Trusted publishing → GitHub Actions, this repository,
   workflow `ts-sdk-release.yml`. Then set "Require two-factor authentication and disallow tokens", and delete
   `NPM_TOKEN`.

**Release**: push the tag `ts-sdk/v1.0.0`; the workflow runs the tests, then from `sdk/typescript`:

```bash
npm publish --provenance --access public
```

**Check before** (locally, from `sdk/typescript`):

```bash
npm pack --dry-run
```

Only `dist/`, `README.md`, `LICENSE` and `package.json` are listed; no tests, no `.env`, no source maps of secrets.

**Check after**

```bash
npm view polar-offline-licenses@1.0.0 version dist.integrity
```

- npmjs.com shows the provenance badge linking to this repository's commit and workflow.
- In a new project with Node 22: `npm install polar-offline-licenses@1.0.0`, then `npm audit signatures` reports
  verified registry signatures and attestations; run the README's quick start.
- Sign the exact file the registry serves and attach it to the GitHub release:

  ```bash
  npm pack polar-offline-licenses@1.0.0 && gpg --armor --detach-sign polar-offline-licenses-1.0.0.tgz
  ```

## crates.io: Rust

The workflow [rust-sdk-release.yml](../.github/workflows/rust-sdk-release.yml) publishes. On a pull request it only runs
the checks and a publish dry run. On a tag `rust-sdk/v<version>` it also requires that the tag is signed, that its commit
is on `master` and that the version is the one in `Cargo.toml`; then it publishes and drafts the GitHub release.

**Once, before the first release**

1. GitHub → the repository → Settings → Environments → New environment `crates-io`. Add yourself as a required reviewer,
   so nothing is published without your approval, and limit deployments to tags matching `rust-sdk/v*`.
2. crates.io accepts trusted publishing only for a crate that exists, so the first release needs a token. Log in to
   crates.io with GitHub, verify your email address there, and create an API token with only the `publish-new` scope,
   limited to the crate `polar-offline-licenses`, with a short expiry. Store it as the **environment** secret
   `CARGO_REGISTRY_TOKEN` of `crates-io` (not a repository secret).

**Once, after the first release** (a release candidate counts)

1. crates.io → the crate → Settings → Trusted Publishing → GitHub: owner `kurkik`, repository `polar-offline-licenses`,
   workflow `rust-sdk-release.yml`, environment `crates-io`.
2. Delete the `CARGO_REGISTRY_TOKEN` secret and revoke the token on crates.io. From then on the workflow gets a
   short-lived token for each release.

**Release**

1. On a branch `release/rust-sdk-<version>`: the version in `sdk/rust/Cargo.toml` and `sdk/rust/README.md`, then
   `cargo check` in `sdk/rust` to update `Cargo.lock`. Open a pull request, wait for the workflow, merge it.
2. Run the integration suite against the sandbox ([TESTING.md](TESTING.md)); the workflow doesn't have the test keys.
3. Tag the merged commit on `master` and push the tag:

   ```bash
   git tag -s rust-sdk/v1.0.0-rc.1 -m "rust-sdk 1.0.0-rc.1"
   ```

   ```bash
   git push origin rust-sdk/v1.0.0-rc.1
   ```

4. Approve the `crates-io` deployment on the workflow run's page.

A published version can't be replaced or deleted, only yanked (`cargo yank --version <version>`). Fix a mistake with the
next version.

**Check before**

```bash
cargo package --list
```

```bash
cargo publish --dry-run
```

Only `src/`, `deployments.json`, `Cargo.toml`, `Cargo.lock`, `README.md`, `LICENSE` and cargo's own
`Cargo.toml.orig` and `.cargo_vcs_info.json` are listed. The workflow checks this list, and runs the tests on Rust 1.85.

**Check after**

- crates.io shows `1.0.0-rc.1`; docs.rs builds the documentation (its page shows no build failure).
- In a new crate: `cargo add polar-offline-licenses@1.0.0-rc.1`, build with Rust 1.85 and stable, run the README's quick
  start.
- Sign the exact file crates.io serves, attach the `.asc` to the draft GitHub release the workflow made, and publish
  the draft:

  ```bash
  curl -fsSL -o polar-offline-licenses-1.0.0-rc.1.crate https://static.crates.io/crates/polar-offline-licenses/polar-offline-licenses-1.0.0-rc.1.crate && gpg --armor --detach-sign polar-offline-licenses-1.0.0-rc.1.crate
  ```

## GitHub release

One release per tag, with the changes since the previous one, and for npm and crates.io the `.asc` files above plus a
`SHA256SUMS` file:

```bash
shasum -a 256 *.tgz *.crate > SHA256SUMS && gpg --armor --detach-sign SHA256SUMS
```

Anyone can then check a download:

```bash
gpg --keyserver keyserver.ubuntu.com --recv-keys 98E24FB7BBFF7ED258D5EAF1BFA6A9C8FBE45EDA
```

```bash
gpg --verify polar-offline-licenses-1.0.0.tgz.asc polar-offline-licenses-1.0.0.tgz
```
