package box.dicts.app.data
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream
internal data class OutputDigest(val sizeBytes:Long,val sha256:String)
internal object OutputReceiptAccess{
 private const val BUFFER=65536
 private fun hex(a:ByteArray)=buildString(a.size*2){a.forEach{b->append("0123456789abcdef"[(b.toInt() ushr 4)and 15]);append("0123456789abcdef"[b.toInt()and 15])}}
 fun digestFile(f:File):OutputDigest{if(!f.isFile||Files.isSymbolicLink(f.toPath()))throw IOException("内部结果不可读");val d=MessageDigest.getInstance("SHA-256");var n=0L;FileInputStream(f).buffered(BUFFER).use{i->val b=ByteArray(BUFFER);while(true){val x=i.read(b);if(x<0)break;if(x==0)continue;n+=x;d.update(b,0,x)}};return OutputDigest(n,hex(d.digest()))}
 fun persistReadGrant(c:Context,u:Uri):String?{val r=c.contentResolver;if(runCatching{r.persistedUriPermissions.any{it.uri==u&&it.isReadPermission}}.getOrDefault(false))return u.toString();return runCatching{r.takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION);u.toString().takeIf{v->r.persistedUriPermissions.any{it.uri==Uri.parse(v)&&it.isReadPermission}}}.getOrNull()}
 fun hasStableReadAccess(c:Context,r:ExternalOutputReceipt):Boolean{if(!r.isValid())return false;if(r.localPath!=null)return runCatching{val f=File(r.localPath);f.isFile&&!Files.isSymbolicLink(f.toPath())&&f.canRead()}.getOrDefault(false);val u=runCatching{Uri.parse(requireNotNull(r.uri))}.getOrNull()?:return false;if(u.authority=="media")return true;val g=r.grantUri?.let{runCatching{Uri.parse(it)}.getOrNull()}?:return false;return runCatching{c.contentResolver.persistedUriPermissions.any{it.uri==g&&it.isReadPermission}}.getOrDefault(false)}
 fun open(c:Context,r:ExternalOutputReceipt):InputStream{if(!r.isValid())throw IOException("收据无效");val s=if(r.localPath!=null){val f=File(r.localPath);if(!f.isFile||Files.isSymbolicLink(f.toPath()))throw IOException("导出文件不可读");FileInputStream(f)}else c.contentResolver.openInputStream(Uri.parse(requireNotNull(r.uri)))?:throw IOException("导出文件不可读");val name=r.archiveEntry?:return s;val z=ZipInputStream(BufferedInputStream(s,BUFFER));while(true){val e=z.nextEntry?:break;if(!e.isDirectory&&e.name==name)return object:FilterInputStream(z){override fun close(){z.close()}};z.closeEntry()};z.close();throw IOException("ZIP条目缺失")}
 fun copyVerified(c:Context,r:ExternalOutputReceipt,out:OutputStream?):OutputDigest{val d=MessageDigest.getInstance("SHA-256");var n=0L;open(c,r).use{i->val b=ByteArray(BUFFER);while(true){val x=i.read(b);if(x<0)break;if(x==0)continue;if(x.toLong()>r.sizeBytes-n)throw IOException("导出文件大小变化");n+=x;d.update(b,0,x);out?.write(b,0,x)}};val v=OutputDigest(n,hex(d.digest()));if(v.sizeBytes!=r.sizeBytes||v.sha256!=r.sha256)throw IOException("导出文件已修改");return v}
 fun fileMatches(f:File,r:ExternalOutputReceipt)=runCatching{digestFile(f).let{it.sizeBytes==r.sizeBytes&&it.sha256==r.sha256}}.getOrDefault(false)
}
