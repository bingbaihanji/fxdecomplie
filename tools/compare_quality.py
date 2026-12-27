"""比较两份 bdec QualityAudit 报告. 退出码: 0 无复编回归, 1 有回归, 2 输入不可比."""

import argparse
import csv
import re
from collections import Counter
from pathlib import Path


def read_report(directory):
    """不允许重复行或未读取到原始字节码的样本混入基线."""
    rows = {}
    with (directory / 'report.tsv').open(encoding='utf-8', newline='') as stream:
        for row in csv.DictReader(stream, delimiter='\t'):
            name = row['name']
            if not name or name in rows or not re.fullmatch('[0-9a-f]{64}', row['sha256'] or ''):
                raise ValueError(f'{directory}: invalid or duplicate class: {name}')
            if not row['status'] or not row['errors']:
                raise ValueError(f'{directory}: incomplete row: {name}')
            rows[name] = row
    if not rows:
        raise ValueError(f'{directory}: empty report')
    return rows


def compare(before, after):
    """逐类核对 SHA-256, 不用净增量掩盖原本可编译的类发生退化."""
    changed = before.keys() ^ after.keys()
    changed.update(name for name in before.keys() & after.keys()
                   if before[name]['sha256'] != after[name]['sha256'])
    if changed:
        raise ValueError('different inputs: ' + ', '.join(sorted(changed)))
    transitions = Counter()
    regressions = []
    for name in sorted(before):
        old, new = before[name]['status'], after[name]['status']
        transitions[old, new] += 1
        if old == 'ok' and new != 'ok':
            regressions.append(name)
    for (old, new), count in sorted(transitions.items()):
        print(f'{old} -> {new}: {count}')
    for name in regressions:
        print(f'REGRESSION {name}: {after[name]["status"]}')
    print(f'TOTAL {len(before)} regressions={len(regressions)}')
    return int(bool(regressions))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('baseline', type=Path)
    parser.add_argument('candidate', type=Path)
    args = parser.parse_args()
    try:
        return compare(read_report(args.baseline), read_report(args.candidate))
    except (OSError, ValueError, KeyError, csv.Error) as error:
        parser.error(str(error))


if __name__ == '__main__':
    raise SystemExit(main())
