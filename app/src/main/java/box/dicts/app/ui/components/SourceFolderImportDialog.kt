package box.dicts.app.ui.components

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import box.dicts.app.ui.components.DictOverlayDialog as OverlayDialog

data class SourceFolderImportSelection(
    val documentUri: Uri,
    val parentDocumentId: String,
    val relativeDirectory: String,
)

private data class FolderLevel(val documentId: String, val name: String)
private data class FolderBrowserEntry(val documentId: String, val name: String, val isDirectory: Boolean)

@Composable
fun SourceFolderImportDialog(
    treeUriText: String,
    onDismiss: () -> Unit,
    onImport: (List<SourceFolderImportSelection>) -> Unit,
) {
    val context = LocalContext.current
    val treeUri = remember(treeUriText) { Uri.parse(treeUriText) }
    val rootId = remember(treeUri) { DocumentsContract.getTreeDocumentId(treeUri) }
    var levels by remember(treeUriText) { mutableStateOf(listOf(FolderLevel(rootId, ""))) }
    var entries by remember(treeUriText) { mutableStateOf(emptyList<FolderBrowserEntry>()) }
    var selected by remember(treeUriText) { mutableStateOf(emptyList<SourceFolderImportSelection>()) }
    var loading by remember(treeUriText) { mutableStateOf(false) }
    var error by remember(treeUriText) { mutableStateOf<String?>(null) }
    val current = levels.last()

    LaunchedEffect(treeUriText, current.documentId) {
        loading = true
        error = null
        try {
            entries = queryFolderEntries(context, treeUri, current.documentId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            entries = emptyList()
            error = exception.message ?: "无法读取文件夹，请重新授权"
        } finally {
            loading = false
        }
    }

    val relativeDirectory = levels.drop(1).joinToString("/") { it.name }
    OverlayDialog(
        show = true,
        title = "选择要处理的文件",
        summary = "点文件夹进入，点文件勾选；处理结果将回到各自原文件夹。已选 " + selected.size + " 个",
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 470.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = relativeDirectory.ifBlank { "已授权目录" },
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (levels.size > 1) {
                    TextButton(
                        text = "上一级",
                        onClick = { levels = levels.dropLast(1) },
                    )
                }
            }
            when {
                loading -> Text("正在读取…", modifier = Modifier.padding(vertical = 16.dp))
                error != null -> Text(error ?: "读取失败", modifier = Modifier.padding(vertical = 16.dp))
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp),
                ) {
                    items(entries, key = { it.documentId }) { entry ->
                        val documentUri = remember(treeUri, entry.documentId) {
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.documentId)
                        }
                        val selectedIndex = selected.indexOfFirst { it.documentUri == documentUri }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !loading) {
                                    if (entry.isDirectory) {
                                        levels = levels + FolderLevel(entry.documentId, entry.name)
                                    } else if (selectedIndex >= 0) {
                                        selected = selected.filterIndexed { index, _ -> index != selectedIndex }
                                    } else {
                                        selected = selected + SourceFolderImportSelection(
                                            documentUri = documentUri,
                                            parentDocumentId = current.documentId,
                                            relativeDirectory = relativeDirectory,
                                        )
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    entry.isDirectory -> "▸"
                                    selectedIndex >= 0 -> "☑"
                                    else -> "□"
                                },
                                modifier = Modifier.width(28.dp),
                            )
                            Text(
                                text = entry.name,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (entries.isEmpty() && !loading && error == null) {
                        item { Text("此文件夹为空", modifier = Modifier.padding(12.dp)) }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DictDialogCancelButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "导入 " + selected.size + " 个",
                    onClick = { onImport(selected) },
                    enabled = selected.isNotEmpty() && !loading,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

private suspend fun queryFolderEntries(
    context: Context,
    treeUri: Uri,
    parentDocumentId: String,
): List<FolderBrowserEntry> = withContext(Dispatchers.IO) {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )
    val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
        ?: error("无法读取授权文件夹")
    cursor.use { result ->
        val idIndex = result.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIndex = result.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIndex = result.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
        if (idIndex < 0 || nameIndex < 0) error("文件提供方未返回必要的目录信息")
        buildList {
            while (result.moveToNext()) {
                val id = result.getString(idIndex)?.takeIf { it.isNotBlank() } ?: continue
                val name = result.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: continue
                val mime = if (mimeIndex >= 0 && !result.isNull(mimeIndex)) result.getString(mimeIndex) else null
                add(FolderBrowserEntry(id, name, mime == DocumentsContract.Document.MIME_TYPE_DIR))
            }
        }.sortedWith(compareBy<FolderBrowserEntry> { if (it.isDirectory) 0 else 1 }.thenBy { it.name.lowercase() })
    }
}
