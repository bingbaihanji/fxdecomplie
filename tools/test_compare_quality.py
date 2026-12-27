"""python -m unittest discover -s tools"""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


class QualityComparisonTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.before, self.after = (Path(temp.name) / name for name in ('old', 'new'))
        for root in (self.before, self.after):
            (root / 'src').mkdir(parents=True)
            (root / 'report.tsv').write_text('name\tsha256\tstatus\terrors\nA\t' + 'a' * 64 + '\tok\t0\n',
                                             encoding='utf-8')

    def compare(self, *args):
        command = [sys.executable, Path(__file__).with_name('compare_quality.py'), self.before, self.after, *args]
        return subprocess.run(command, capture_output=True, text=True)

    def test_same_total_different_methods(self):
        for root, method in ((self.before, 'first'), (self.after, 'second')):
            (root / 'src/A.log').write_text(f'source-cleanup[compile-safety-net] missing-return (method {method})\n',
                                             encoding='utf-8')
        result = self.compare('--check-p0')
        self.assertEqual(1, result.returncode)
        self.assertIn('A.second: missing-return +1', result.stdout)
        (self.after / 'src/A.log').write_text(
            'source-cleanup[compile-safety-net] constructor-super-order (method A$Inner)\n', encoding='utf-8')
        result = self.compare('--check-p0')
        self.assertEqual(1, result.returncode)
        self.assertIn('A.A$Inner: constructor-super-order +1', result.stdout)

    def test_count_duplicate_declarations_not_summary(self):
        line = 'source-cleanup[compile-safety-net] undeclared-variable (method read)\n'
        (self.before / 'src/A.log').write_text(2 * line, encoding='utf-8')
        (self.after / 'src/A.log').write_text(line + 'source-cleanup summary (method read): undeclared-variable=1\n',
                                               encoding='utf-8')
        result = self.compare('--check-p0')
        self.assertEqual(0, result.returncode)
        self.assertIn('P0 before=2 after=1 added=0', result.stdout)

    def test_only_explicit_check_requires_logs(self):
        self.assertEqual(0, self.compare().returncode)
        self.assertEqual(2, self.compare('--check-p0').returncode)
