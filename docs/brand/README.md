# Mauna's hero image

The hero was made with Jasper Blues for Mauna, then brightened to golden hour with gpt-image-2. The
site's moving hero is the same picture set in motion by LTX-2.5, run through Fornax4j.

- `hero-golden-hour.png`: the full-size original (1536×1024).
- `hero.jpg`: the web-size copy. The site uses the same file as `site/hero.jpg`, and as the picture a shared link shows
  (`og:image`).
- `site/hero-loop.webm` and `site/hero-loop.mp4`: the motion, an 8-second loop of drifting cloud and valley mist over the
  same frame. The site plays it muted behind the hero, with `hero.jpg` as its poster, and shows only the still to anyone
  who asks for reduced motion.

## The README's splash

`readme-splash.jpg` is the picture at the top of the README: the site's hero lockup (the Mauna mark, the wordmark, the
tagline and the line under it) over `hero.jpg`, at 1600×800. `readme-splash.html` lays it out with the site's hero CSS:
the dark top gradient, the text shadow and the soft plate behind the text. The plate is larger than the site's, with a
wider flat core, so the text keeps WCAG AA contrast against the sky (see `site/README.md`). Measure again after changing
the page or the hero.

After changing the page, the hero or the site's hero text, render it again from the repository root with Google Chrome
and ImageMagick (the Ubuntu font must be installed, or the page falls back to another face):

```sh
google-chrome-stable --headless --hide-scrollbars --force-device-scale-factor=1 --window-size=1600,800 --screenshot=/tmp/readme-splash.png "file://$PWD/docs/brand/readme-splash.html" && magick /tmp/readme-splash.png -strip -quality 88 -sampling-factor 4:2:0 -interlace JPEG docs/brand/readme-splash.jpg
```
