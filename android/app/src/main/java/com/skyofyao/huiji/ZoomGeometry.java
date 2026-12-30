package com.skyofyao.huiji;

/** Pure pixel geometry; EXIF acts before the user's clockwise rotation. */
final class ZoomGeometry {
    final int rawWidth, rawHeight, imageWidth, imageHeight;
    final double a,b,c,d,e,f;
    int width=1,height=1;
    double scale=1,left=0,top=0;
    boolean fitted=true;

    ZoomGeometry(int rawWidth,int rawHeight,int exif,int rotation) {
        if(rawWidth<=0||rawHeight<=0||rotation%90!=0)throw new IllegalArgumentException("图片尺寸或方向无效");
        this.rawWidth=rawWidth;this.rawHeight=rawHeight;
        double[] p0=orient(0,0,exif),p1=orient(1,0,exif),p2=orient(0,1,exif);
        int w=exif>=5&&exif<=8?rawHeight:rawWidth,h=exif>=5&&exif<=8?rawWidth:rawHeight;
        int turns=((rotation%360)+360)%360/90;
        for(int i=0;i<turns;i++){
            p0=new double[]{h-p0[1],p0[0]};p1=new double[]{h-p1[1],p1[0]};p2=new double[]{h-p2[1],p2[0]};
            int t=w;w=h;h=t;
        }
        imageWidth=w;imageHeight=h;a=p1[0]-p0[0];b=p2[0]-p0[0];c=p0[0];d=p1[1]-p0[1];e=p2[1]-p0[1];f=p0[1];
    }
    private double[] orient(double x,double y,int o){
        switch(o){
            case 2:return new double[]{rawWidth-x,y};case 3:return new double[]{rawWidth-x,rawHeight-y};
            case 4:return new double[]{x,rawHeight-y};case 5:return new double[]{y,x};
            case 6:return new double[]{rawHeight-y,x};case 7:return new double[]{rawHeight-y,rawWidth-x};
            case 8:return new double[]{y,rawWidth-x};default:return new double[]{x,y};
        }
    }
    double[] rawToUpright(double x,double y){return new double[]{a*x+b*y+c,d*x+e*y+f};}
    double[] uprightToRaw(double x,double y){double det=a*e-b*d;return new double[]{(e*(x-c)-b*(y-f))/det,(-d*(x-c)+a*(y-f))/det};}
    double fitScale(){return Math.min(width/(double)imageWidth,height/(double)imageHeight);}
    void fit(){scale=fitScale();fitted=true;clamp();}
    void resize(int w,int h){double x=(width/2.0-left)/scale,y=(height/2.0-top)/scale;width=Math.max(1,w);height=Math.max(1,h);if(fitted)fit();else{left=width/2.0-x*scale;top=height/2.0-y*scale;clamp();}}
    void zoom(double next,double x,double y){double ix=(x-left)/scale,iy=(y-top)/scale;scale=Math.max(fitScale()/2,Math.min(Math.max(8,fitScale()*8),next));left=x-ix*scale;top=y-iy*scale;fitted=false;clamp();}
    void pan(double x,double y){left+=x;top+=y;clamp();}
    void clamp(){double w=imageWidth*scale,h=imageHeight*scale;left=w<=width?(width-w)/2:Math.max(width-w,Math.min(0,left));top=h<=height?(height-h)/2:Math.max(height-h,Math.min(0,top));}
    double[] save(){return new double[]{scale,(width/2.0-left)/scale/imageWidth,(height/2.0-top)/scale/imageHeight,fitted?1:0};}
    void restore(double[] state){if(state==null||state.length<4)return;for(double n:state)if(!Double.isFinite(n))return;if(state[3]>0){fit();return;}scale=Math.max(fitScale()/2,Math.min(Math.max(8,fitScale()*8),state[0]));left=width/2.0-state[1]*imageWidth*scale;top=height/2.0-state[2]*imageHeight*scale;fitted=false;clamp();}
    /** Raw-pixel bounds of the visible viewport, before integer clipping. */
    double[] visibleRaw(){
        double minX=rawWidth,minY=rawHeight,maxX=0,maxY=0;
        for(int i=0;i<4;i++){double[] p=uprightToRaw(((i%2==0?0:width)-left)/scale,((i<2?0:height)-top)/scale);minX=Math.min(minX,p[0]);maxX=Math.max(maxX,p[0]);minY=Math.min(minY,p[1]);maxY=Math.max(maxY,p[1]);}
        return new double[]{Math.max(0,minX),Math.max(0,minY),Math.min(rawWidth,maxX),Math.min(rawHeight,maxY)};
    }
    static int sample(int width,int height,long pixelBudget,int edgeBudget){int s=1;while(((long)((width+s-1)/s)*((height+s-1)/s)>pixelBudget)||((Math.max(width,height)+s-1)/s>edgeBudget))s*=2;return s;}
}
