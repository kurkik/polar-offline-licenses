# Releasing the SDKs

All four SDKs and the server move from `1.0.0-SNAPSHOT` to `1.0.0` together, once each passes its unit and
integration tests ([TESTING.md](TESTING.md)). `-SNAPSHOT` versions are never published.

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

**Once**

1. Log in to crates.io with GitHub, create an API token with the `publish-new` and `publish-update` scopes, and run
   `cargo login` (it stays in `~/.cargo/credentials.toml`).
2. After `1.0.0` exists: crates.io → the crate → Settings → Trusted Publishing → GitHub, this repository, workflow
   `rust-sdk-release.yml`. Later releases need no token; revoke the one from step 1 if you like.

**Release**: the first time locally, from `sdk/rust`:

```bash
cargo publish
```

Later: push the tag `rust-sdk/v1.0.1`; the workflow publishes.

**Check before**

```bash
cargo package --list
```

```bash
cargo publish --dry-run
```

Only `src/`, `Cargo.toml`, `README.md` and `LICENSE` are listed. The MSRV job (Rust 1.85) is green.

**Check after**

- crates.io shows `1.0.0`; docs.rs builds the documentation (its page shows no build failure).
- In a new crate: `cargo add polar-offline-licenses@1.0.0`, build with Rust 1.85 and stable, run the README's quick
  start.
- Sign the exact file crates.io serves and attach it to the GitHub release:

  ```bash
  curl -fsSL -o polar-offline-licenses-1.0.0.crate https://static.crates.io/crates/polar-offline-licenses/polar-offline-licenses-1.0.0.crate && gpg --armor --detach-sign polar-offline-licenses-1.0.0.crate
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
