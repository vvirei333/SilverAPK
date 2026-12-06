# Firmware manifest

`SilverAPK` downloads payloads from GitHub Releases. The release must attach:

- `manifest.json` (this schema)
- the image files named in it

The app fetches:

```
https://github.com/vvirei333/SilverAPK/releases/latest/download/manifest.json
```

and installs verified files under `Android/data/dev.silver.shell/files/firmware/`.

## Schema

```json
{
  "version": "0.1.0",
  "payloads": [
    {
      "id": "kernel",
      "kernel": { "file": "...", "url": "...", "sha256": "...", "size": 123 },
      "disk":   { "file": "...", "url": "...", "sha256": "...", "size": 456 }
    }
  ]
}
```

- `id`: `kernel`, `toolbox`, `os` (the app selects the matching boot-menu item).
- `sha256`: lowercase hex; downloaded files are rejected on mismatch.
- `size`: exact byte length.
- `disk` is optional.

Generate the entries after building the images:

```sh
sha256sum silver-kernel.img silver-os.img silver-sfs.img
stat -c '%n %s' silver-kernel.img silver-os.img silver-sfs.img
```

`manifest.example.json` is a template with zero hashes; do not publish it as-is.

## GPU pack (`gpu.json`)

`GPU acceleration` in the app reads:

```
https://github.com/vvirei333/SilverAPK/releases/latest/download/gpu.json
```

```json
{
  "version": "0.1.0",
  "gpu": "adreno-750",
  "files": [
    { "file": "...", "url": "...", "sha256": "...", "size": 123 }
  ]
}
```

Files are verified with the same SHA-256/size rules and staged under
`Android/data/dev.silver.shell/files/gpu/`. `gpu` is informational; the APK
matches the pack to the detected Adreno model before installing. A missing
release is reported as `Failed: HTTP 404` in the card, and nothing is staged.
