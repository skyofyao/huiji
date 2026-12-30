package android.util;
import java.io.*;
import java.nio.file.*;
/** Host fixture for exercising store calls; Android's implementation is used by the APK. */
public final class AtomicFile {
    public static boolean failNextStartWrite;
    public static int successfulStartsBeforeFailure = -1;
    private final File base, backup;
    public AtomicFile(File file) { base=file; backup=new File(file+".bak"); }
    public File getBaseFile() { return base; }
    public FileInputStream openRead() throws IOException { if(backup.exists()) Files.move(backup.toPath(),base.toPath(),StandardCopyOption.REPLACE_EXISTING); return new FileInputStream(base); }
    public FileOutputStream startWrite() throws IOException { if(failNextStartWrite || successfulStartsBeforeFailure==0) { failNextStartWrite=false; successfulStartsBeforeFailure=-1; throw new IOException("Synthetic atomic-save failure"); } if(successfulStartsBeforeFailure>0)successfulStartsBeforeFailure--; if(base.exists()) Files.move(base.toPath(),backup.toPath(),StandardCopyOption.REPLACE_EXISTING); return new FileOutputStream(base); }
    public void finishWrite(FileOutputStream output) { try { output.close(); } catch(IOException e) { throw new RuntimeException(e); } backup.delete(); }
    public void failWrite(FileOutputStream output) { try { output.close(); if(backup.exists()) Files.move(backup.toPath(),base.toPath(),StandardCopyOption.REPLACE_EXISTING); else base.delete(); } catch(IOException e) { throw new RuntimeException(e); } }
}
