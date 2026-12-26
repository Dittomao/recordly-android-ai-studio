# Bundled wallpapers

The app ships eight curated background wallpapers under
`app/src/main/assets/renderer/wallpapers/` (also mirrored in
`tapswoop-upstream/public/wallpapers/`). The former macOS/Windows/Recordly
wallpapers and the uncurated leftovers were removed on 2026-12-26.

| File | Picker label | Original attachment | Notes |
|---|---|---|---|
| `aurora-mesh.png` | Aurora Mesh | `sandeep-kumar-iiZRKZWJhbE-unsplash.png` | Unsplash photo by Sandeep Kumar |
| `lavender-waves.png` | Lavender Waves | `pinkyartz-NmX4RsV_wz8-unsplash.png` | Unsplash illustration by pinkyartz |
| `ember-grain.jpg` | Ember Grain | `magicpattern-iAR6yhCkrxc-unsplash.jpg` | Unsplash artwork by MagicPattern |
| `iris-grain.jpg` | Iris Grain | `magicpattern-bevXKKL7E9g-unsplash.jpg` | Unsplash artwork by MagicPattern |
| `violet-haze.jpg` | Violet Haze | `magicpattern-65O4Dw6-xLg-unsplash.jpg` | Unsplash artwork by MagicPattern |
| `midnight-gradient.jpg` | Midnight Gradient | `magicpattern-8h_tctpq4h0-unsplash.jpg` | Unsplash artwork by MagicPattern; default wallpaper |
| `emerald-nebula.jpg` | Emerald Nebula | `green-abstract-gradient-background.jpg` | Project-supplied abstract background |
| `blue-glass.jpg` | Blue Glass | `alex-shuper-easvYe4ixJk-unsplash.jpg` | Unsplash photo by Alex Shuper |

## Licence notes

- The seven Unsplash-named files were supplied as Unsplash images and are used
  under the [Unsplash License](https://unsplash.com/license): free to use and
  modify, attribution appreciated but not required; they may not be sold
  unmodified or used to build a competing stock/wallpaper service.
- `emerald-nebula.jpg` is the abstract gradient supplied with the wallpaper
  update; record its original source here if a stock/library licence page is
  available.
- PNGs were flattened to opaque RGB PNG so transparent pixels can never expose
  black behind a wallpaper.

## Aspect-ratio behaviour

The renderer draws wallpapers with cover positioning rather than stretching or
letterboxing:

- Preview: `[data-preview-background]` uses Tailwind `bg-cover bg-center`
  inside the project's chosen aspect-ratio box.
- Export: modern and legacy exporters use `drawSourceCoverToCanvas` /
  `applyCoverLayoutToSprite` to scale the source to the larger dimension and
  centre-crop it to the exact export width/height.
- Wallpaper picker thumbnails use `object-cover`.

Verified on 2026-12-26 by exporting a short test clip with every bundled
wallpaper at 16:9, 9:16, 1:1, 4:5, 4:3, 16:10 and 10:16 and matching each
exported frame's corner pixels to the cover-cropped source image — 56/56
exports filled the frame with no bars. The default and Touch-frame wallpaper is
`/wallpapers/midnight-gradient.jpg`; removed legacy wallpaper paths fall back
to it through `resolveAvailableWallpaperPath`.
