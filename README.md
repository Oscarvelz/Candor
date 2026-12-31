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
- **Also:** crop and straighten, text, background blur, enlarge 2x and 4x
- Drafts that survive, before and after, full-resolution JPEG, PNG or WebP

The screen and the saved file come out of the same code (`Compositor`), so what
is shown is what is exported. `engine/` is plain Kotlin with no Android in it;
its tests run with `gradle :app:testDebugUnitTest`. On work branches the `Check`
workflow also runs the app on an emulator and keeps the captures.

Everything runs on the device. The app declares INTERNET for one job only:
downloading the optional AI model pack from this repo's own release when the
user taps Download, each file checked by its SHA-256. Photos never leave.
