# ZIP64 checks for repeated artifact archiving

These tests exercise the [candidate for issue #50](https://github.com/uninformedpowerpoints-ship-it/compress-artifacts-plugin/commit/097634919f47394b51179e66c66c5f3f807cef83) on the fork's test branch. They cover two independent reasons a ZIP might require ZIP64. They use local workspaces and the plugin's real archive update method.

## Many small entries

```sh
mvn -B -ntp -Dtest=Zip64EntryCountTest,Zip64HttpDownloadTest test
```

`Zip64EntryCountTest` seeds an ordinary ZIP with 65,534 entries. It appends two artifacts, opens the 65,536-entry result with the JDK reader, then asks the plugin to replace one artifact and add another. It verifies the final count, all 65,537 payloads and cleanup of staging files. Seeding the first ZIP directly avoids creating 65,534 files on disk.

`Zip64HttpDownloadTest` starts Jenkins with the same seed ZIP. Two real archive steps save a file, replace it and add another. The test removes `résumé.txt` from the workspace between steps to verify that Jenkins still serves its original bytes. It checks all 65,537 names through the artifact manager and compares five HTTP downloads byte for byte. A successful build alone cannot detect missing downloads.

The fork's Linux workflow requires both tests to pass without skips alongside the Pipeline and Docker tests.

## A compressed entry larger than 4 GiB

This optional test needs more than 20 GiB of free temporary space. It writes several GiB of deterministic data and can take several minutes. The fork workflow leaves it off.

Run the following in a new PowerShell session from the test branch.

```powershell
$env:CRAZY_BIG = 'OK'
mvn -B -ntp -Dtest=CompressedZip64UpdateTest test
```

Check that the test ran once with zero skips. It verifies the compressed size, CRC, timestamp and hashes of both compressed and extracted data after appending another artifact beyond the 4 GiB offset. It then replaces the large file with a small one, checks both files through Jenkins and verifies that no staging ZIP remains.

Codex assisted with these tests and their verification.
