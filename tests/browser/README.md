# Browser checks

Two scripts that drive the real pages of `app/` in Chromium, with a pretend
sensor box: `fakebt.js` stands in for Web Bluetooth and keeps Android's rule of
one Bluetooth operation at a time.

They are not part of `npm test` or of CI. They need
[Playwright](https://playwright.dev) with Chromium, and `python3` with the
`powerkettle` package's dependencies (the saved files are read back with
`python -m powerkettle info`). From the repository root:

```sh
npm install --no-save playwright && npx playwright install chromium   # once
node tests/browser/record-page.cjs   # the record page: connect, record, markers, save, link loss, reload
node tests/browser/offline.cjs       # app/sw.js: the pages without a connection, and updates
```

Each script prints its checks and ends with `ALL PASSED` or the number of
failures. A word after the file name runs only the scenarios whose name
contains it: `node tests/browser/offline.cjs O9`.

`record-page.cjs` can check the deployed site instead of the local files:

```sh
PK_BASE=https://matias-ceau.github.io/power-kettle node tests/browser/record-page.cjs
```

Run both after a change to `app/`. They prove what Chromium does on a desk, not
what Chrome does on the phone.
