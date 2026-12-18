# Releasing Mauna

A release puts Mauna on Maven Central as `org.fornax4j:mauna:<version>`: its jar with sources and javadoc, and
the plugin jar, Mauna as a Fornax4j server plugin, as the `fornax-plugin` classifier. All are signed. Central can't
replace a version once it's there, so a release that goes wrong after the upload is fixed by the next patch version.

| # | Step | Done when |
|---|---|---|
| 1 | **Version:** `gradle.properties` says the release's version (`0.2.0`, no `-SNAPSHOT`), and `CHANGELOG.md` has its entry, merged to main | CI is green on that commit |
| 2 | **Dry run:** `gh workflow run release.yml --ref main` (a dry run by default) | it builds, tests and signs every artifact into a local repository with a key made for the run, checks them (`scripts/check-publication.sh`: the files, their signatures, the POM) and that the plugin jar builds again the same; its summary lists the artifacts and the plugin jar's SHA-256 |
| 3 | **Tag:** push `v<version>` on that commit | the `build` job passes, checking the tag against `gradle.properties` |
| 4 | **Upload:** a maintainer approves the `publish` job in the `release` environment | it uploads and releases through the Central Portal, and its summary gives the plugin jar's SHA-256; then it makes the tag's GitHub release, its notes the version's `CHANGELOG.md` entry, with the docs download attached ([below](#the-docs-download)) |
| 5 | **Check:** the `verify-central` job | Central serves the plugin jar, and it is the one uploaded and the tag's build, byte for byte |
| 6 | **Next:** main goes to the next `-SNAPSHOT` | |

The `publish` job alone sees the signing key and the Central Portal's credentials: the `SIGNING_KEY`,
`SIGNING_PASSWORD`, `CENTRAL_PORTAL_USERNAME` and `CENTRAL_PORTAL_PASSWORD` secrets of the `release` environment.
The build and the dry run use none.

Once, before the first release: the group (`gradle.properties`) is a namespace verified on the Central Portal, and the
`release` environment has required reviewers, as without them the `publish` job runs without waiting for an approval.
`SIGNING_KEY` is the ASCII-armoured secret key (`gpg --armor --export-secret-keys <key id>`), and its public key is on a
key server Central reads, such as keys.openpgp.org, as Central refuses signatures it can't check.
A run by hand that isn't a dry run must be on a `v*` tag; it publishes as a tag's push does.

## The docs download

Each release attaches Mauna's docs as Markdown, for people who give a project's docs to an assistant:
`mauna-docs-<version>.zip` (the README, the pages in `docs/` and the changelog, at their paths in the repository) and
`mauna-docs-<version>.md` (the same pages in one file), each with a `.sha256` that `sha256sum -c` checks. Their relative
links and images are made absolute at the release's tag, so they still work read anywhere else.
`scripts/docs-bundle.sh <version> <out dir>` makes them, the same bytes each time; the build job runs it, so a dry run
checks them too. It also writes the release's notes, `notes.md`, from the version's `## <version>` entry in
`CHANGELOG.md`, and fails without one. It also makes `llms.txt` and `llms-full.txt` for the Mauna page to serve: run it
at the release's tag, and update the page as `site/README.md` says.

If the upload to Central passed but the GitHub release step failed, don't rerun the job (the upload would fail, the
version being on Central); make the release by hand from the run's `docs` artifact (`gh run download <run id> -n docs`,
kept 7 days), or from `scripts/docs-bundle.sh <version> <out dir>` run at the tag, which gives the same files. In that
folder: `gh release create v<version> --verify-tag --title "Mauna <version>" --notes-file notes.md`, unless the release
is already there, and then, either way, `gh release upload v<version> --clobber mauna-docs-<version>.*`.

## Maven Central refusing a runner

Central now and then answers a runner `429 Too Many Requests`. Every job fetches the build's dependencies in one step,
`scripts/gradle-fetch.sh`, which tries a refused download again on the same host, up to four tries 30, 60 and 120 s
apart, and shows what the server answered; it never turns to another host or a mirror. The `gradle-deps` job fetches
them before the approval, into a cache kept for the run, and checks the cache is there. `publish` and
`verify-central` restore it, so after the approval they download nothing (`verify-central` builds `--offline`). If
`gradle-deps` fails, rerun it: that costs no approval. If `publish` fails because the cache is missing, rerun
`gradle-deps`: GitHub runs `publish` again after it, for a new approval, and the cache being keyed on the run, it
finds it.
