# Signing (overwrite installs)

All distributed momoBox APKs are signed with one pinned internal keystore
(`momobox-internal.jks`, alias `momobox`), kept outside git at
`~/workspace/momobox/signing/` with its password alongside (600).
`keystore.properties` in the repo root (gitignored) points the build at it;
debug and release both use it, so any build installs over any other and
keeps app data. Bump `versionCode` on every distributed build.

Never fall back to the auto-generated debug key for a distributed APK: it
is regenerated per machine/HOME, and a signature change forces uninstall
(data loss). CI must inject the same keystore via secrets
(`MOMOBOX_KEYSTORE_BASE64` + password) and write `keystore.properties`
before building; until then CI artifacts are not overwrite-compatible
with local builds.

One-time note: builds before 1.1.0/10101 used ephemeral debug keys, so the
first pinned-key build may require one uninstall; after that, overwrite
installs work.
