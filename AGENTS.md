# Repository guidance

## CI catalog and documentation

When changing this extension, update its entry and the matching English GitHub Pages guide in the central [QuPath CI catalog](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-catalog) as part of the same change. Keep released versions, compatible QuPath versions, dependency and model instructions, menu labels, workflow ports, and training instructions accurate. Verify a published JAR before listing it in the catalog. For an unreleased change, update the matching guide when needed and advance the catalog entry as part of publishing the release.

Edit the catalog repository's source data and guide content, then run `python tools/build.py` and `python tools/build.py --check` there. Include the catalog and Pages update with the extension change and link the two changes when they are reviewed or published separately.
