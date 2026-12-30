# AOSP JSON — host tests only

These six Java files are copied without modification from the Android Open Source Project `platform/libcore` repository:

https://android.googlesource.com/platform/libcore/+/de876a01b29230b877c9f408348c38a90ee724a5/json/src/main/java/org/json/

The vendored bytes were compared with all six files at that exact commit. Their copyright headers remain intact. They are licensed under the Apache License, Version 2.0; the complete license is in [LICENSE](LICENSE). This license applies to these files independently of the repository's MIT license.

The JSON implementation is used by JVM host tests because the Android SDK's `android.jar` supplies API stubs. The APK uses Android's system `org.json`; no vendored JSON source is included in application builds.

`../../json-annotations` contains small, project-authored compile-time annotation substitutes for this host test setup. They are not copied Android implementations or runtime dependencies.

| File | SHA-256 |
| --- | --- |
| JSON.java | a2cc5e4bf64bfe3edd73c6a14409f3200640454051d9947ee79f16a2396a19b1 |
| JSONArray.java | 24f10dbe57a9228b8aec8a891355c26285e7fc4e070a2f826a080300e3ca4180 |
| JSONException.java | 26e10aae9c209dabbc8f15b4156fe9fdc87f5d9d2cb2d2f078b475a61ba0df7d |
| JSONObject.java | b7770e43fdad8415e8f5c37a7dc06a7c1ffb3a16c557887ded1479f3116c868f |
| JSONStringer.java | 8772ac80610cd62e906330152b09864c471a0921f199f4b9d670d98050e3d86c |
| JSONTokener.java | 744c9ffb50c2472d7269c8d64a7d8331ea1a1691fb6536619ac9590e9ebbbd4b |
