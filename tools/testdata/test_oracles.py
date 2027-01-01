import unittest

import oracles


class VersionTest(unittest.TestCase):
    def test_an_old_mp4box_may_not_judge(self):
        for said in ('MP4Box - GPAC version 2.2.1-revrelease', 'GPAC version 26.06-rev0', 'cannot run: nothing', ''):
            self.assertIn('older than 26.07', oracles.too_old('MP4Box', said))
        for said in ('MP4Box - GPAC version 26.07-rev0-ga07cbfff-master', 'GPAC version 26.08', 'GPAC version 27.01-DEV'):
            self.assertIsNone(oracles.too_old('MP4Box', said))
        self.assertIsNone(oracles.too_old('sox', 'sox version 14.4'))

    def test_linux_builds_its_mp4box(self):
        for target in ('linux-x64', 'linux-arm64', 'windows-x64'):
            self.assertEqual(['26.07'], [row['version'] for row in oracles.rows(target)
                                         if 'MP4Box' in dict(oracles.provided(row))], target)


if __name__ == '__main__':
    unittest.main()
