# Disposable PR #23 acceptance

Only the exact temporary branch in the same repository can trigger this workflow. The GitHub source
object must have the original PR head and actual main as parents and the exact pre-reviewed
$cd48054df14b6b3ae249733143788873354daddc $tree. Its commit ID may differ from the equivalent local
witness. The QA-only commit is not the merge candidate, never changes the product source, and does
not change the main branch or the open PR's ref.

- Download only the locked host/SDK packages; NDK SHA-1 is Google's published archive checksum.
  The production Gradle wrapper verifies Gradle 9.3.1 and pins package/native toolchain revisions;
  the resolved BC 1.87 jar is checked again before Android installation.
- Require usable Linux KVM, boot with forced acceleration and no software fallback, then read back
  the exact production APK from an offline fresh Android 11/x86_64 guest. No other PR is in scope.
- Drive Android's real DocumentsUI and the product's buttons. Use a generated JDK17 PKCS12 and
  separately generated negative JKS; only the synthetic fixture is accessible. Never install the
  generated toy APKs themselves.
- Assert JKS rejected; desktop PKCS12 imported with exact certificate; ordinary APK has a different
  cert; explicit denial does not create a version; reapproval produces a separate correctly named
  APK with the imported cert. Read archived bytes, both SHA values and both certs again after app
  restart. An absent, failed, or skipped case is not a pass.
- Publish only the small structured runner/case receipts and allowlisted PNG evidence. Test keys,
  passwords, APKs, device XML, raw runner log and complete system log are not exported.
