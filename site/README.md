# Site

Mauna's one-page site: plain HTML, no build step. Open `index.html` in a browser.

`.github/workflows/pages.yml` publishes this folder to GitHub Pages on each push to `main` that changes it, at
https://liberation-data.com/mauna/. Links between the site's files stay relative, since the site is served under `/mauna/`.

`hero.jpg` is a copy of `docs/brand/hero.jpg`, the hero made with Jasper Blues for Mauna (see `docs/brand/README.md`).
Keep the two the same: the Pages workflow checks it.

`hero-loop.webm` and `hero-loop.mp4` are the hero in motion (see `docs/brand/README.md`), played muted and looped over
the same framing as the still, which is their poster. With reduced motion asked for, the page removes the video and
shows the still. Both are anchored 30% from the top, so wide windows keep the moving clouds and the peak.

The text over the hero keeps WCAG AA contrast (4.5:1 for small text, 3:1 for large) against the photo and the video's
brightest frames, from 390 to 5120 pixels wide: a soft dark plate sits behind the text. Measure again after changing the
hero, its framing or the plate.

Numbers on the page are measured, not targets: say on the page how and where each one was timed.

`llms.txt` and `llms-full.txt` are Mauna's docs for assistants, from the latest release: at each release, run
`scripts/docs-bundle.sh <version> <out dir>` at the release's tag, copy the two here, and change the version in the
page's docs download links (the zip, the one file and the release) and in the line under them. The Pages workflow
checks that the three name the same release.
