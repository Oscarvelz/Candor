# Candor engine files

The AI models that the Candor app downloads when asked. This branch holds only
these files; the app reads them from one exact commit of it, so it has to stay.

- `MODELS.txt`: what each file does, who made it, its licence and its SHA-256
- `LICENSES.txt`: the licence texts
- `SHA256SUMS`: a fingerprint for every file here

`lama.onnx` is over GitHub's limit for one file, so it is kept in two parts:
`lama.onnx.part0` followed by `lama.onnx.part1`. MODELS.txt gives the fingerprint of the joined file.
