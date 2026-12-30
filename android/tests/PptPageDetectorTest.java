package com.skyofyao.huiji;

import java.util.Arrays;
import java.util.Random;

/** Synthetic geometry/noise tests exercise the real offline detector, not a forced center crop. */
public final class PptPageDetectorTest {
    private static int assertions;
    private static void check(boolean value, String message) { assertions++; if (!value) throw new AssertionError(message); }
    private static byte[] scene(int width, int height, double[] quad, boolean noisy, boolean writing) {
        byte[] out = new byte[width * height];
        Random noise = new Random(20261017);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            boolean page = quad != null && inside(quad, x / (width - 1.0), y / (height - 1.0));
            int value = page ? 222 + x * 15 / width : 35 + x * 13 / width;
            if (page && writing && y % 31 > 9 && y % 31 < 15 && x % 75 < 60
                    && x > width * .2 && x < width * .76 && y > height * .25 && y < height * .74) value = 42;
            if (noisy) value += noise.nextInt(31) - 15;
            out[y * width + x] = (byte) Math.max(0, Math.min(255, value));
        }
        return out;
    }
    private static boolean inside(double[] quad, double x, double y) {
        for (int i = 0; i < 4; i++) { int j = (i + 1) % 4;
            if ((quad[j * 2] - quad[i * 2]) * (y - quad[i * 2 + 1])
                    - (quad[j * 2 + 1] - quad[i * 2 + 1]) * (x - quad[i * 2]) < 0) return false;
        }
        return true;
    }
    private static void detects(double[] quad, int width, int height, boolean noisy, boolean writing, String label) {
        PptPageDetector.Result result = PptPageDetector.detectGray(scene(width, height, quad, noisy, writing), width, height);
        check(result.found(), label + " should be detected: " + result.reason);
        check(result.confidence > .6, label + " confidence");
        for (int i = 0; i < 8; i++) check(Math.abs(result.points[i] - quad[i]) < .032,
                label + " corner " + i + " " + Arrays.toString(result.points));
    }
    public static void main(String[] args) {
        double[] trapezoid = {.17, .15, .84, .23, .77, .84, .23, .78};
        detects(trapezoid, 480, 360, false, false, "clean perspective screen");
        detects(trapezoid, 480, 360, true, true, "noisy perspective screen with slide text");
        detects(new double[]{.12,.18,.91,.12,.88,.81,.18,.87}, 420, 560, true, true, "portrait phone holding PPT");
        detects(new double[]{.03,.20,.85,.13,.89,.85,.06,.79}, 640, 360, true, true, "off-center page");
        byte[] blank = new byte[320 * 240]; Arrays.fill(blank, (byte) 180);
        check(!PptPageDetector.detectGray(blank, 320, 240).found(), "uniform wall has no page");
        check(!PptPageDetector.detectGray(scene(320,240,null,true,false),320,240).found(), "noise in dark room has no page");
        byte[] noise = new byte[320 * 240]; new Random(1).nextBytes(noise);
        check(!PptPageDetector.detectGray(noise,320,240).found(), "random texture must not form page");
        byte[] circle = scene(320,240,null,true,false);
        for (int y=0;y<240;y++) for (int x=0;x<320;x++) if (Math.pow((x-160)/110.0,2)+Math.pow((y-120)/85.0,2)<1) circle[y*320+x]=(byte)235;
        check(!PptPageDetector.detectGray(circle,320,240).found(), "bright curved blob must not form page");
        double[] full = {0,0,1,0,1,1,0,1};
        check(!PptPageDetector.detectGray(scene(320,240,full,true,false),320,240).found(), "full image is not a detected screen boundary");
        double[] tiny = {.40,.40,.55,.40,.55,.55,.40,.55};
        check(!PptPageDetector.detectGray(scene(320,240,tiny,false,false),320,240).found(), "tiny bright object rejected");
        check(PptPageDetector.validQuadrilateral(trapezoid,.01), "convex manual crop valid");
        check(!PptPageDetector.validQuadrilateral(new double[]{.1,.1,.9,.9,.9,.1,.1,.9},.01), "bow-tie crop rejected");
        check(!PptPageDetector.validQuadrilateral(new double[]{.1,.1,.9,.1,.5,.2,.1,.9},.01), "concave crop rejected");
        check(!PptPageDetector.validQuadrilateral(new double[]{0,0,1,0,Double.NaN,1,0,1},.01), "NaN rejected");
        check(!PptPageDetector.validQuadrilateral(new double[]{0,0,1,0,1,1.01,0,1},.01), "out of range rejected");
        double[] rotated=trapezoid.clone(); for(int i=0;i<4;i++) rotated=PptPageDetector.rotatePoints(rotated,90);
        for(int i=0;i<8;i++) check(Math.abs(rotated[i]-trapezoid[i])<.00001,"quarter turn round trip "+i);
        check(PptPageDetector.rotatePoints(trapezoid,45)==null,"unsupported rotation rejected");
        int[] argb=new int[960*720];byte[] base=scene(480,360,trapezoid,true,true);
        for(int y=0;y<720;y++)for(int x=0;x<960;x++){int v=base[(y/2)*480+x/2]&255;argb[y*960+x]=0xff000000|v<<16|v<<8|v;}
        check(PptPageDetector.detect(argb,960,720).found(),"large ARGB image downsampled and detected");
        System.out.println("PptPageDetectorTest: "+assertions+" assertions passed");
    }
}
