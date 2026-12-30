package android.os;
import java.util.*;
/** Deterministic explicit event pump: tests never sleep or run Android. */
public class Handler { public static final List<Runnable> queue=new java.util.concurrent.CopyOnWriteArrayList<>(); public Handler(){} public Handler(Looper l){}
 public boolean post(Runnable r){queue.add(r);return true;} public boolean postDelayed(Runnable r,long delay){queue.add(r);return true;}
 public void removeCallbacks(Runnable r){queue.removeIf(v->v==r);} public void removeCallbacksAndMessages(Object o){queue.clear();}
 public static void runTurn(){List<Runnable> turn=new ArrayList<>(queue);queue.clear();for(Runnable r:turn)r.run();}
}
