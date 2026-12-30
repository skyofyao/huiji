package android.graphics;
public class Bitmap { public boolean recycled; public void recycle(){recycled=true;} public boolean isRecycled(){return recycled;} }
