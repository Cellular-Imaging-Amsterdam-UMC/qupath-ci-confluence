"""Compare a complete CI Confluence run with the archived Incucyte 2516 analysis masks."""

from __future__ import annotations

import argparse
import csv
import json
import re
from collections import defaultdict
from pathlib import Path

import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import numpy as np
import tifffile
from PIL import Image


def read_csv(path):
    with path.open(newline='', encoding='utf-8-sig') as file:
        return list(csv.DictReader(file))


def write_csv(path, rows):
    with path.open('w', newline='', encoding='utf-8') as file:
        writer = csv.DictWriter(file, fieldnames=tuple(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def key(well):
    match = re.fullmatch(r'([A-Z]+)0*(\d+)', well)
    if not match:
        raise ValueError(f'Invalid well: {well}')
    return match[1] + str(int(match[2]))


def archived_masks(root):
    task = root / 'EssenFiles' / 'Jobs' / '1000000000'
    directories = sorted(path for path in task.iterdir() if path.is_dir())
    return {(time, key(well), int(site)): file
            for time, path in enumerate(directories, 1)
            for file in path.glob('*-BaPhLabels.tif')
            for well, site, _ in [file.stem.split('-')]}


def full_grid(mask, shape):
    if mask.shape == shape:
        return mask
    return np.asarray(Image.fromarray(mask).resize((shape[1], shape[0]), resample=Image.Resampling.NEAREST))


def compare(run, references):
    result = []
    groups = defaultdict(list)
    seen = set()
    for row in read_csv(run / 'confluence-fields.csv'):
        if row['status'] != 'MEASURED':
            raise ValueError(f'Unexpected skipped frame in plate 2516: {row}')
        well, t, site = row['well'], int(row['t']), int(row['field'].split('/')[-1])
        ident = (t, key(well), site)
        if ident in seen:
            raise ValueError(f'Duplicate measurement: {ident}')
        seen.add(ident)
        reference = tifffile.imread(references[ident]) > 0
        with Image.open(run / row['mask']) as raster:
            prediction = full_grid(np.asarray(raster) > 0, reference.shape)
        a = int(np.count_nonzero(reference))
        b = int(np.count_nonzero(prediction))
        intersection = int(np.count_nonzero(reference & prediction))
        reference_percent, measured = a * 100 / reference.size, float(row['confluence_pct'])
        if abs(b * 100 / reference.size - measured) > 1e-8:
            raise ValueError(f'Exported mask and measured coverage differ: {ident}')
        result.append(dict(well=well, field=site, time=t, hours=float(row['hours']), reference_pct=reference_percent,
                           confluence_pct=measured, error_pp=measured-reference_percent,
                           dice=(2 * intersection / (a + b) if a + b else 1.0)))
        groups[(well, t)].append((a, reference.size))
    if seen != references.keys() or len(result) != 504:
        raise ValueError(f'Expected the 504 original image/label pairs, found {len(result)} measurements.')
    curves = []
    for row in read_csv(run / 'confluence-wells.csv'):
        well, t = row['well'], int(row['t'])
        a, total = map(sum, zip(*groups[(well, t)]))
        measured = float(row['confluence_pct'])
        if int(row['measured_fields']) != 9:
            raise ValueError(f'Unexpected field count: {well} time {t}')
        curves.append(dict(well=well, time=t, hours=float(row['hours']), reference_pct=a*100/total,
                           confluence_pct=measured, error_pp=measured-a*100/total))
    if len(curves) != 56:
        raise ValueError('Expected eight well curves with seven acquisition points each.')
    return result, curves


def plot_curves(curves, output):
    wells = sorted({row['well'] for row in curves})
    ymax = min(100, 5 + max(max(x['reference_pct'], x['confluence_pct']) for x in curves))
    fig, axes = plt.subplots(2, 4, figsize=(12, 6), sharex=True, sharey=True, layout='constrained')
    for ax, well in zip(axes.ravel(), wells, strict=True):
        rows = [r for r in curves if r['well'] == well]
        hours = [row['hours'] for row in rows]
        ax.plot(hours, [r['reference_pct'] for r in rows], 'o-', color='#546274', label='Incucyte archive')
        ax.plot(hours, [r['confluence_pct'] for r in rows], 's--', color='#147668', label='CI Confluence')
        ax.set_title(well, loc='left')
        ax.set_ylim(0, ymax)
        ax.grid(axis='y', alpha=.3)
    axes[0, 0].legend(loc='upper left', fontsize=8)
    fig.suptitle('Incucyte 2516 — confluence per well')
    fig.supxlabel('Acquisition time (h)')
    fig.supylabel('Covered area (%)')
    fig.savefig(output, dpi=175)
    plt.close(fig)


def plot_example(root, run, references, output):
    rows = {(r['well'], int(r['t']), int(r['field'].split('/')[-1])): r for r in read_csv(run / 'confluence-fields.csv')}
    fig, axes = plt.subplots(2, 3, figsize=(12, 6), layout='constrained')
    for column, time in enumerate((1, 4, 7)):
        reference_path = references[(time, 'B4', 5)]
        folders = re.fullmatch(r'(\d\d)y(\d\d)m(\d\d)d(\d\d)h(\d\d)', reference_path.parent.name).groups()
        yy, mm, dd, hh, minute = folders
        raw = root / 'EssenFiles' / 'ScanData' / (yy + mm) / dd / (hh + minute) / '2516' / 'B4-5-Ph.tif'
        pixels = tifffile.imread(raw)
        reference = tifffile.imread(reference_path) > 0
        with Image.open(run / rows['B04', time, 5]['mask']) as raster:
            predicted = full_grid(np.asarray(raster) > 0, reference.shape)
        yslice, xslice = slice(320, 720), slice(500, 940)
        low, high = np.quantile(pixels, [.01, .99])
        rgb = np.repeat(np.clip((pixels.astype(float)-low)/(high-low), 0, 1)[..., None], 3, axis=2)
        merged = rgb.copy()
        matches = reference & predicted
        for mask, color in [(matches, (.12, .68, .47)), (reference & ~predicted, (.81, .23, .62)), (predicted & ~reference, (1., .62, .08))]:
            merged[mask] = merged[mask] * .30 + np.array(color) * .70
        axes[0, column].imshow(rgb[yslice, xslice]); axes[1, column].imshow(merged[yslice, xslice])
        axes[0, column].set_title(f'{(time-1)*12} h')
        for row in (0, 1): axes[row, column].set_axis_off()
    fig.suptitle('Well B04, field 5 — same cropped region over time\nGreen overlap · magenta archived mask only · amber CI Confluence only')
    fig.savefig(output, dpi=175)
    plt.close(fig)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ('archive', 'run', 'output'):
        parser.add_argument(field, type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    references = archived_masks(args.archive)
    fields, curves = compare(args.run, references)
    write_csv(args.output / 'mask-comparison.csv', fields)
    write_csv(args.output / 'curve-comparison.csv', curves)
    result = dict(
        compared_fields=len(fields), compared_wells=len(set(row['well'] for row in fields)),
        compared_well_timepoints=len(curves),
        field_mae_pp=round(float(np.mean([abs(r['error_pp']) for r in fields])), 4),
        field_signed_bias_pp=round(float(np.mean([r['error_pp'] for r in fields])), 4),
        mean_dice=round(float(np.mean([r['dice'] for r in fields])), 4),
        well_timepoint_mae_pp=round(float(np.mean([abs(r['error_pp']) for r in curves])), 4),
        reference_coverage_min_pct=round(min(r['reference_pct'] for r in fields), 4),
        reference_coverage_max_pct=round(max(r['reference_pct'] for r in fields), 4),
    )
    (args.output / 'comparison.json').write_text(json.dumps(result, indent=2)+'\n', encoding='utf-8')
    plot_curves(curves, args.output / 'incucyte-2516-curves.png')
    plot_example(args.archive, args.run, references, args.output / 'incucyte-2516-mask-overlap.png')
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
