# Candor

Our own photo cleaning and editing app. The same tools as the classic
magic-eraser apps, without the meter: no credits, no quota, no ads, no
account, no subscription, and no photo ever leaves the phone.

- **Looks and light:** 30 looks in six families, your own saved looks, `.cube`
  import, curves, colour mixer, split tone, clarity, noise and sharpening
- **Layers:** photos, adjustments and colour fills with blend modes, masks,
  clipping, reorder, and a deep undo
- **Select, cut out, remove:** tap to add or take away, edges refined to the
  photo, brush, fill from the rest of the picture
- **Collage:** 2 to 12 photos, dividers you drag, swap by holding, page shapes,
  spacing, corners, shadow and grounds
- **Batch:** one look, size and format on up to 100 photos at once
- **Also:** crop and straighten, text, background blur, AI noise cleaning, enlarge 2x and 4x
- **No loss, however often you edit:** the picked file is kept and every opening
  starts from it; crops can be reopened; edits run in floating point and are
  rounded once. Named history steps and versions live in the draft
- **Export:** format, size, quality with the real file size, camera details kept,
  without the place, or removed, border, signature. JPEG from quality 90 on keeps
  its color at full detail
- Drafts that survive, before and after, full-resolution JPEG, PNG or WebP

The screen and the saved file come out of the same code (`Compositor`), so what
is shown is what is exported. `engine/` is plain Kotlin with no Android in it;
its tests run with `gradle :app:testDebugUnitTest`. On work branches the `Check`
workflow also runs the app on an emulator and keeps the captures.

Everything runs on the device. The app declares INTERNET for one job only:
downloading the optional AI engines from this repo when the user taps Download,
each file checked by its SHA-256. Photos never leave.

## AI engines

| Tool | Everyday | Best quality |
|---|---|---|
| Select | SAM 2.1 small (Meta), Apache-2.0 | |
| Cutout | IS-Net, Apache-2.0; MODNet for people, Apache-2.0 | BiRefNet lite (Peng Zheng et al.), MIT |
| Remove | LaMa (Samsung Research), Apache-2.0 | |
| Blur | Depth Anything V2 Small, Apache-2.0; YuNet faces, MIT | |
| Noise | NAFNet (Megvii Research), MIT | SCUNet (Kai Zhang et al.), Apache-2.0 |
| Enlarge | Real-ESRGAN general, BSD-3-Clause | 4xNomosWebPhoto RealPLKSR by Philip Hofmann, CC BY 4.0 |

The files live on the `engines-v2` branch and in the `models-v1` release;
`models-manifest-v2.txt` has their sources and fingerprints. The app reads one
exact commit of that branch, so the branch has to stay.
