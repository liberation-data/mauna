# Site

Mauna's one-page site: plain HTML, no build step. Open `index.html` in a browser.

`.github/workflows/pages.yml` publishes this folder to GitHub Pages on each push to `main` that changes it, at
https://liberation-data.com/mauna/. Links between the site's files stay relative, since the site is served under `/mauna/`.
The one exception is the footer's elements strip: its link to this page is absolute, as on every site's copy (below).

`hero.jpg` is a copy of `docs/brand/hero.jpg`, the hero made with Jasper Blues for Mauna (see `docs/brand/README.md`).
Keep the two the same: the Pages workflow checks it.

`hero-loop.webm` and `hero-loop.mp4` are the hero in motion (see `docs/brand/README.md`), played muted and looped over
the same framing as the still, which is their poster. With reduced motion asked for, the page removes the video and
shows the still. Both are anchored 30% from the top, so wide windows keep the moving clouds and the peak.

`mauna-explainer.mp4` is the explainer video in the page's Watch section (`#watch`): 98.9 s, 1920 by 1080, H.264
and AAC, with its index at the front of the file (`-movflags +faststart`) so it starts playing before it has all
loaded. `mauna-explainer.jpg` is its poster, a 1280-pixel frame from its opening title. `mauna-explainer.vtt` is its
English captions, about a sentence to a cue, the narration's exact words and the demo's call with each speaker named,
timed from the video's own audio: when the video changes, time them again from the new cut.

The text over the hero keeps WCAG AA contrast (4.5:1 for small text, 3:1 for large) against the photo and the video's
brightest frames, from 390 to 5120 pixels wide: a soft dark plate sits behind the text. Measure again after changing the
hero, its framing or the plate.

Numbers on the page are measured, not targets: say on the page how and where each one was timed.

`llms.txt` and `llms-full.txt` are Mauna's docs for assistants, from the latest release: at each release, run
`scripts/docs-bundle.sh <version> <out dir>` at the release's tag, copy the two here, and change the version in the
page's docs download links (the zip, the one file and the release), in the line under them, and in the hero's "Latest
release" line. The Pages workflow checks that they all name the same release.

The footer's elements strip, Liberation Data's projects as the four elements of Embabel Worlds with Earth lit here, is a
copy of its one source, the Liberation Data site's `shared/elements-footer/`: the HTML between the page's
`<!-- elements-footer` and `<!-- /elements-footer -->` comments, and its styles from the `/* elements-footer:` comment
to `/* /elements-footer.css */`. Change it there, not here; its README says how to copy it again. The page sets only
its colours, after the copied styles. The Pages workflow runs `scripts/check-elements-footer.sh`, which fails a pull
request while the copy differs from the source on its `master` in the line, the links, the names or the marks; on a
push it only warns, so the deploy goes ahead.
