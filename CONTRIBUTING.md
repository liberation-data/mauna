# Contributing

Issues and pull requests are welcome. Before starting on a larger change, open an issue so the approach can be agreed
first.

Build and test with `./gradlew build` (JDK 25). It runs Spotless and the tests, the plugin's tests in a real Fornax4j
server included. `./gradlew compatTest` also runs Deepgram's and OpenAI's SDKs against Mauna (it needs uv and Node).
A test run keeps its temp files under `build/test-tmp/`, and fails if a test leaves one there.

## Earlier history

Mauna was developed in a private repository before it was published here. Its commits are kept as they were, but the
issue and pull request numbers in their messages, up to and including the commit that added this file, refer to that
repository's discussion, which isn't public. Numbers in later commits refer to this repository.
