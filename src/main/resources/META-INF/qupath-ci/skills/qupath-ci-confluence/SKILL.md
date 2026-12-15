---
name: qupath-ci-confluence
description: Measure cell coverage per image, well and acquisition time in QuPath CI Workflow.
---

# Confluence in CI Workflow

Use the `CONFLUENCE` step. Inspect `workflow_context`, confirm the intended images or HCS plates and well IDs, and validate the graph. Use `IMAGES` for measuring plates with a texture threshold or pixel classifier. Connect `OBJECTS` to limit the existing-cell-mask method to fields with routed object coverage. A separate Images connection is optional when using Objects. `IMAGES` forwards the input images. `RESULTS` connects to `SAVE_RESULTS` or `ANALYSIS`. In CI Analysis, the table keys in `request.json` are `<step_id>_confluence_fields` and `<step_id>_confluence_wells`, using underscores for hyphens.

Settings `method` accepts `TEXTURE`, `PIXEL_CLASSIFIER` or `CELLS`. For label-free phase contrast start with `TEXTURE`, `channel` set to the exact phase channel name or blank for automatic selection, `downsample` 2, `sigma` 0.8 measurement pixels and `threshold` 0.070. Review representative overlays before applying the settings to other plates. For `PIXEL_CLASSIFIER`, set `classifier` to the saved QuPath project classifier or `classifierFile` to a QuPath classifier JSON. Set `foreground` to its exact cell class. For `CELLS`, use native cell objects or set `cellClass` to the class of full-cell masks. A union counts overlapping masks once.

`z`, `first`, `last` and `roiFrame` are one-based. `last` 0 means the final time point. A blank `include` measures the whole field. Set `include` and `exclude` to explicit annotation classes on the reference Z/T plane to use a fixed region throughout the series. Set `masks` to true for binary PNG masks. Optional `focusLimit` and `jumpLimit` flag frames for review. A threshold of 0 disables the respective flag. Unreadable and missing frames are recorded with blank coverage. A readable field with zero occupied pixels counts as zero.

Open Results to inspect curves, plate coverage, overlays and skipped frames. Preserve well, field, replicate and calibrated time when interpreting curves. Use the covered area divided by the summed valid area at well level. Confluence is an area fraction. Use cell counts or appropriate labels for proliferation or viability endpoints.

The user starts HCS plate workflows in the QuPath GUI after checking the selected wells. Follow the workflow skill's image-count rule for any other AI-triggered run.

## Reference

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#confluence

- CONFLUENCE (IMAGES, OBJECTS → IMAGES, RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-confluence

Large grids are measured in 512-sample tiles, with neighbouring samples for the Gaussian and focus operators. Only tile interiors contribute to the totals. Counts are 64-bit. Optional PNG masks stream at the requested grid resolution. The small preview is for display only. Choose downsample 1 for full resolution. Larger values trade spatial resolution for speed.
