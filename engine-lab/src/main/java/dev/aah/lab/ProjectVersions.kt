package dev.aah.lab

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import java.io.File

internal fun StudioLibrary.saveApk(project: ProjectSession, record: StudioTaskRecord?, input: SourceInput?,
    apk: ProjectApk, identity: ProjectArtifactIdentity, tests: String?,
    publishArchive: ((StudioVersion, () -> Unit) -> Unit)? = null,
) =
    save(requireNotNull(project.uri).toString(), project.name, record, input,
        outputs = mapOf(apk.displayName to apk.file),
        packageName = apk.applicationId, certificate = identity.signer, expectedApk = identity.sha256,
        tests = tests.orEmpty(), summary = record?.task ?: "来源未知", publishArchive = publishArchive)

internal fun StudioLibrary.migrate(app: Context, project: ProjectSession) {
    val old = project.apk ?: return
    if (project.uri == null || list().any { it.buildFile == old.file.name }) return
    val identity = inspectProjectArtifact(app, old)
    saveApk(project, null, null, old, identity, null)
}

internal fun StudioVersion.installed(app: Context): Boolean {
    val path = apkPath ?: return false
    val info = try { app.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES) }
        catch (_: PackageManager.NameNotFoundException) { return false }
    val apk = info.applicationInfo ?: return false
    val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
    return apk.splitSourceDirs.isNullOrEmpty() && signer.toByteArray().inputStream().studioHash() == certificate &&
        File(apk.sourceDir).inputStream().studioHash() == files.getValue(path)
}

internal fun StudioVersion.shareMimeType(path: String): String {
    if (path == apkPath) return "application/vnd.android.package-archive"
    return archiveTextMimeType(path)
}

internal fun archiveTextMimeType(path: String) = when (OfflinePreviewKind.fromPath(path)) {
    OfflinePreviewKind.HTML -> "text/html"
    OfflinePreviewKind.SVG -> "image/svg+xml"
    null -> "text/plain"
}

internal fun StudioLibrary.share(app: Context, version: StudioVersion, path: String): Intent {
    val file = file(version, path)
    val uri = FileProvider.getUriForFile(app, app.packageName + ".project-apks", file, path.substringAfterLast('/'))
    return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type = version.shareMimeType(path)
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = android.content.ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }, null)
}

internal fun StudioLibrary.export(app: Context, version: StudioVersion, path: String, target: Uri): String {
    val input = file(version, path)
    checkNotNull(app.contentResolver.openOutputStream(target, "wt")) { "无法打开导出位置" }.use { output ->
        input.inputStream().use { it.copyTo(output) }
    }
    val readBack = try { app.contentResolver.openInputStream(target) } catch (_: SecurityException) { null }
    if (readBack == null) return "已写出，目标不允许回读"
    check(readBack.studioHash() == version.files.getValue(path)) { "导出内容校验失败" }
    return "导出完成，SHA-256 一致"
}

internal fun Uri.originalGrant(): Uri = DocumentsContract.buildTreeDocumentUri(requireNotNull(authority),
    DocumentsContract.getTreeDocumentId(this))
