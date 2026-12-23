# Reikai Upscale

An unofficial fork of [Reikai](https://github.com/unseensnick/Reikai) that upscales manga and webtoon pages
2× on the **Google Tensor G5 NPU** with [LiteRT](https://ai.google.dev/edge/litert), while you read and after a
chapter downloads.

> **Not part of Reikai.** Report anything about this fork here, never to Reikai's repository. Everything else
> about the app (sources, library, reader) is Reikai's: see its README and documentation.

## What it adds

- **Live upscaling** in the high quality (WebGPU) reader. The page on screen goes first, then the next pages up
  to the preload count. A tall webtoon strip shows its upscaled top while the rest is still working.
- **Upscaling on download**, optional. Each downloaded page is replaced by its 2× version (WebP, or JPEG past
  16,383 px). The originals are not kept. A page that could not be upscaled stays as it was, and live upscaling
  can still take it. Chapters are upscaled one at a time, in queue order, while the rest go on downloading.
- **Auto webtoon mode by page shape.** Reikai's own goes by a series' tags and source. Here a series whose last
  downloaded chapter was mostly tall pages also opens in long strip. A mode set for the series always wins.
- **A 512 MB disk cache** of live results, so a page is upscaled once. Strips too big for one file are cached in
  slices.
- Pages the models cannot take are left as they are: animated, HDR, transparent, or wider than the chosen limit.

Settings live in the reader's **Filters** tab (live upscaling, models, preload count, width limit, cache) and in
**Settings → Downloads** (upscale on download and its model). The download queue and its notification show the
progress.

## Requirements

- A phone with **Google Tensor G5** (the Pixel 10 series). The fork is built and tested on a Pixel 10 Pro XL.
  Elsewhere the app works as Reikai does, without upscaling.
- Live upscaling needs the high quality renderer.

## Models

The models are **not** in this repository or in the APK. Each one is compiled ahead of time for the Tensor G5 NPU
with LiteRT 2.4.2, the version the app ships. A model compiled for another LiteRT or NPU driver version may not
load: the Filters tab then says it "would not load on the NPU", and it needs compiling again.

Import them in the reader's Filters tab (**Import model**, several at once is fine). These file names are known,
with tuned settings:

| File | Model | Default for |
|---|---|---|
| `artcnn-c4f32-ds-x2_g5_half.tflite` | ArtCNN C4F32 DS 2× | live reading |
| `artcnn-c4f32-dn-x2_g5_half.tflite` | ArtCNN C4F32 DN 2× (softer on screentones) | |
| `artcnn-r8f64-rgb-x2_g5_half.tflite` | ArtCNN R8F64 RGB 2× | upscaling on download |
| `realesrgan-animevideov3-x2_g5_half.tflite` | Real-ESRGAN AnimeVideo v3 2× (stronger JPEG smoothing) | |

The download model can also be **Auto**: Real-ESRGAN for webtoons, ArtCNN R8F64 for paged manga, chosen for each
chapter. A long strip reading mode set for the series settles it, then the shape of the chapter's pages, then the
series' tags. When only one of the two models is installed, it takes both.

Any other `.tflite` is imported as a custom model. It has to take one 256 × 256 RGB tile as float32 NHWC in
0..1 and return the 512 × 512 result the same way.

Real-ESRGAN and custom models shift colours a little, so their output is held to the page's own: local colour
follows the source, and a grey page stays grey.

## Installing

Get the APK from [Releases](https://github.com/Orifarius/reikai-img-upscale/releases) (`arm64-v8a` for a Pixel). It is signed with this fork's own key and
its package is `app.reikai.upscale`, so it installs **beside** Reikai, not over it, and each release updates the
last one in place. Obtainium can follow the releases.

## How the fork keeps up with Reikai

- Every day [`sync-upstream.yml`](workflows/sync-upstream.yml) merges the commit the newest official Reikai
  nightly was built from into the `nightly` branch. When that needs a person (a conflict, or upstream changing
  workflow files), it opens an issue, *Upstream sync is stuck*, and closes it once a sync succeeds.
- Every push to `nightly` that changes the app builds, tests and publishes a signed release
  ([`fork-nightly.yml`](workflows/fork-nightly.yml)).
- The fork's code lives in `app/src/main/java/reikai/reader/upscale/`. Its hooks in Reikai's files are marked
  `// RU` (Reikai Upscale), apart from Reikai's own `// RK` markers.

## Building

As for Reikai. A local build can put models into the APK with `-PtensorG5ModelsDir=/path/to/models`; never commit
them.
