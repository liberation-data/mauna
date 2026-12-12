# Releasing Mauna

A release puts Mauna on Maven Central as `com.liberation-data:mauna:<version>`: its jar with sources and javadoc, and
the plugin jar, Mauna as a Fornax4j server plugin, as the `fornax-plugin` classifier. All are signed. Central can't
replace a version once it's there, so a release that goes wrong after the upload is fixed by the next patch version.

| # | Step | Done when |
|---|---|---|
| 1 | **Version:** `gradle.properties` says the release's version (`0.1.0`, no `-SNAPSHOT`), merged to main | CI is green on that commit |
| 2 | **Dry run:** `gh workflow run release.yml --ref main` (a dry run by default) | it builds, tests and signs every artifact into a local repository with a key made for the run; its summary lists the artifacts and the plugin jar's SHA-256 |
| 3 | **Tag:** push `v<version>` on that commit | the `build` job passes, checking the tag against `gradle.properties` |
| 4 | **Upload:** a maintainer approves the `publish` job in the `release` environment | it uploads and releases through the Central Portal, and its summary gives the plugin jar's SHA-256 |
| 5 | **Check:** the `verify-central` job | Central serves the plugin jar, and it is the tag's build, byte for byte |
| 6 | **Next:** main goes to the next `-SNAPSHOT` | |

The `publish` job alone sees the signing key and the Central Portal's credentials: the `SIGNING_KEY`,
`SIGNING_PASSWORD`, `CENTRAL_PORTAL_USERNAME` and `CENTRAL_PORTAL_PASSWORD` secrets of the `release` environment.
The build and the dry run use none.
