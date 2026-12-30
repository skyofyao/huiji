package com.skyofyao.huiji;

/** Host-JVM tests; no device, credentials, photographs, network or Android stubs. */
public final class ZoomGeometryTest {
    private static int checks;
    private static void check(boolean value,String label){checks++;if(!value)throw new AssertionError(label);}
    private static void near(double a,double b,String label){check(Math.abs(a-b)<1e-7,label+" "+a+" != "+b);}
    public static void main(String[] arguments){
        ZoomGeometry g=new ZoomGeometry(4000,3000,1,0);g.resize(1000,800);near(g.scale,.25,"fit");near(g.left,0,"fit left");near(g.top,25,"fit vertical center");
        g.zoom(1,500,400);g.pan(-300,-200);double anchorX=380,anchorY=310;
        double ix=(anchorX-g.left)/g.scale,iy=(anchorY-g.top)/g.scale;g.zoom(2,anchorX,anchorY);
        near((anchorX-g.left)/g.scale,ix,"pinch anchor x");near((anchorY-g.top)/g.scale,iy,"pinch anchor y");
        double[] state=g.save();g.resize(800,1000);near(g.scale,2,"rotation preserves actual scale");near(g.save()[1],state[1],"rotation preserves center x");near(g.save()[2],state[2],"rotation preserves center y");
        ZoomGeometry restored=new ZoomGeometry(4000,3000,1,0);restored.resize(800,1000);restored.restore(state);near(restored.scale,g.scale,"recreate scale");near(restored.left,g.left,"recreate x");near(restored.top,g.top,"recreate y");
        restored.pan(1e8,1e8);near(restored.left,0,"pan right clamp");near(restored.top,0,"pan down clamp");restored.pan(-1e8,-1e8);near(restored.left,restored.width-restored.imageWidth*restored.scale,"pan left clamp");near(restored.top,restored.height-restored.imageHeight*restored.scale,"pan up clamp");
        restored.fit();double[] fit=restored.save();ZoomGeometry fitRestored=new ZoomGeometry(4000,3000,1,0);fitRestored.resize(1600,900);fitRestored.restore(fit);check(fitRestored.fitted,"fit mode preserved");near(fitRestored.scale,.3,"fit recomputed");
        for(int orientation=1;orientation<=8;orientation++)for(int rotation=-90;rotation<=360;rotation+=90){
            ZoomGeometry basis=new ZoomGeometry(400,300,orientation,rotation);double[] corners={0,0,400,0,400,300,0,300};
            double minX=1e9,minY=1e9,maxX=-1,maxY=-1;
            for(int i=0;i<4;i++){double x=corners[2*i],y=corners[2*i+1];double[] upright=basis.rawToUpright(x,y);double[] raw=basis.uprightToRaw(upright[0],upright[1]);near(raw[0],x,"EXIF inverse x");near(raw[1],y,"EXIF inverse y");minX=Math.min(minX,upright[0]);minY=Math.min(minY,upright[1]);maxX=Math.max(maxX,upright[0]);maxY=Math.max(maxY,upright[1]);}
            near(minX,0,"upright origin x");near(minY,0,"upright origin y");near(maxX,basis.imageWidth,"upright width");near(maxY,basis.imageHeight,"upright height");
            basis.resize(1000,800);double[] raw=basis.visibleRaw();near(raw[0],0,"fit region left");near(raw[1],0,"fit region top");near(raw[2],400,"fit region right");near(raw[3],300,"fit region bottom");
        }
        ZoomGeometry mirror=new ZoomGeometry(400,300,2,0);near(mirror.rawToUpright(0,0)[0],400,"EXIF flip horizontal");
        ZoomGeometry cw=new ZoomGeometry(400,300,6,0);near(cw.rawToUpright(0,0)[0],300,"EXIF clockwise x");near(cw.rawToUpright(400,0)[1],400,"EXIF clockwise y");
        int[][] sizes={{12000,9000},{8160,6144},{100000,10000},{1920,1080},{1,100000}};
        for(int[] size:sizes)for(long budget:new long[]{2_000_000,4_000_000}){int sample=ZoomGeometry.sample(size[0],size[1],budget,4096);long w=(size[0]+sample-1)/sample,h=(size[1]+sample-1)/sample;check(w*h<=budget,"sample pixel bound");check(Math.max(w,h)<=4096,"sample texture bound");check((sample&(sample-1))==0,"power of two sample");}
        g.zoom(1,500,400);double[] region=g.visibleRaw();check(region[2]-region[0]<=g.width+.00001,"1:1 only visible width");check(region[3]-region[1]<=g.height+.00001,"1:1 only visible height");
        System.out.println("ZoomGeometryTest: "+checks+" checks passed (host JVM; no device claims)");
    }
}
