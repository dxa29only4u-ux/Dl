# HyprLoad

Minimal Android direct-download app.

- Paste a direct HTTP/HTTPS URL.
- Detect HTTP byte-range support.
- Use up to 30 parallel connections when supported.
- Fall back to one streaming connection otherwise.
- Save completed files in Downloads.

Remote ZIP extraction is not included in this first build; it will be added and tested separately.

GitHub Actions builds a debug APK on pushes to main. Download it from the workflow Artifacts section.
