# Site

Mauna's one-page site: plain HTML, no build step. Open `index.html` in a browser.

`.github/workflows/pages.yml` publishes this folder to GitHub Pages on each push to `main` that changes it, at
https://liberation-data.com/mauna/. Links between the site's files stay relative, since the site is served under `/mauna/`.

`hero.jpg` is a copy of `docs/brand/hero.jpg`, the dusk hero made with Jasper Blues for Mauna (see `docs/brand/README.md`).
Keep the two the same: the Pages workflow checks it.

Numbers on the page are measured, not targets: say on the page how and where each one was timed.
