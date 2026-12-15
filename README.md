# CI Confluence for QuPath

Large grids are measured in 512-sample tiles, with neighbouring samples for the Gaussian and focus operators. Only tile interiors contribute to the totals. Counts are 64-bit. Optional PNG masks stream at the requested grid resolution. The small preview is for display only. Choose downsample 1 for full resolution. Larger values trade spatial resolution for speed.

[QuPath CI catalog and documentation](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/)

CI Confluence measures cell-covered area in 2D fields and in HCS time series in QuPath 0.7.0. It uses the original acquisition times when available. Coverage is the sum of covered area divided by the sum of valid area. At well level, eligible field areas are added before calculating the percentage. Replicates, time points and area units are kept separate.

## Use in QuPath

1. Install the CI Confluence JAR in the QuPath extensions directory and restart QuPath.
2. Open a project, then choose **Extensions → CI Confluence → Measure confluence…**. Select saved project images. Open a sample image to preview the early, middle or late frame.
3. Use **Local texture** on the phase-contrast channel, a saved QuPath pixel classifier with an exact foreground class, or **Existing cell masks**. The cell-mask method uses QuPath cell areas or full object masks with a chosen class. Overlapping masks contribute their union.
4. Choose the Z plane and time range. To reuse an analysis region throughout a series, specify inclusion and exclusion annotation classes on the reference Z/T plane. Save those project annotations before running. Allow optional binary PNG mask output at the measurement resolution.
5. Open the report to inspect well curves, plate coverage, representative overlays and any skipped frames. A successful zero-coverage measurement counts as zero. The CSVs include valid area, covered area, calibrated time, focus score, field identifiers and flags for user-defined focus or abrupt changes.

Local texture computes the Gaussian-weighted deviation divided by local mean intensity on the measurement grid. The defaults come from a pilot with the Incucyte 2516 archive. Preview coverage on representative early, middle and late frames before using the same settings on other plates. The per-field CSV records the resolution of exported masks.

## CI Workflow and local AI

Use CI Workflow 0.1.11 or later. Connect **Images** from Project images, HCS Plate or another image step. To use existing cell masks, connect **Annotations & detections**. CI Confluence forwards the project images and supplies **Results** for Save Results or CI Analysis. CI Analysis 0.5.7 or later exposes each connected table in `request.json` under `<step_id>_confluence_fields` and `<step_id>_confluence_wells`. The Results button on the Confluence step opens its interactive report.

CI MCP Server 0.1.2 or later lists the `qupath-ci-confluence` skill when the extension is installed. HCS plate workflows are started in QuPath after the user checks the plate selection.

## Build and verification

Build with JDK 25 and `gradlew.bat build -PqupathAppDir=PATH` on Windows. Set `PATH` to the `app` directory of QuPath 0.7.0. The output is `build/libs/qupath-ci-confluence-0.1.0.jar`.

`tools/ConfluenceSmoke.java` checks zero coverage, ROI exclusion, overlap of cell masks, the native QuPath classifier and area-weighted well aggregation. `tools/Test-Incucyte2516.ps1` runs a plate with 72 fields and seven time points through HCS Plate, Confluence, CI Analysis and Save Results. Its comparison script measures overlap and confluence differences against the 504 archived phase masks, and plots the 56 well/time measurements. The archived masks are the comparison reference. Independent hand masks are needed for an accuracy assessment.
