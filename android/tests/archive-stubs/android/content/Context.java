package android.content;
import java.io.File;
/** Host-only fixture; never included in the APK. */
public class Context {
    private final File directory;
    public Context(File directory) { this.directory=directory; directory.mkdirs(); }
    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return directory; }
    public File getCacheDir() { File cache = new File(directory.getParentFile(), directory.getName()+"-cache"); cache.mkdirs(); return cache; }
    public ContentResolver getContentResolver() { throw new UnsupportedOperationException("Host tests use image bytes; no Android content resolver"); }
}
