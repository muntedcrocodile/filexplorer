import unittest
from verify_instrumentation_manifest import read_instrumentation


class InstrumentationManifestTest(unittest.TestCase):
    # The pinned aapt2 36.0.0 format from a genuinely signed release test APK.
    block = '''      E: instrumentation (line=9)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.test.InstrumentationTestRunner" (Raw: "android.test.InstrumentationTestRunner")
        A: http://schemas.android.com/apk/res/android:targetPackage(0x01010021)="dev.muntedcrocodile.filexplorer" (Raw: "dev.muntedcrocodile.filexplorer")
'''

    def test_actual_target_and_runner_ignore_other_app_names(self):
        self.assertEqual(('android.test.InstrumentationTestRunner', 'dev.muntedcrocodile.filexplorer'),
                         read_instrumentation(self.block + '''      E: application (line=16)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="foreign.App" (Raw: "foreign.App")
'''))

    def test_missing_duplicate_or_foreign_element_cannot_supply_target(self):
        for manifest in ['', self.block + self.block,
                         self.block.replace('E: instrumentation', 'E: application'),
                         self.block.replace(':targetPackage', ':label')]:
            with self.subTest(manifest=manifest), self.assertRaises(ValueError):
                read_instrumentation(manifest)

    def test_duplicate_attribute_is_refused(self):
        with self.assertRaises(ValueError):
            read_instrumentation(self.block + self.block.splitlines()[1] + '\n')


if __name__ == '__main__':
    unittest.main()
