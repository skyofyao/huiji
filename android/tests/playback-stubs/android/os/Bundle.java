package android.os;
import java.util.*;
public class Bundle { private final Map<String,Object> values=new HashMap<>();
 public void putString(String k,String v){values.put(k,v);} public String getString(String k){return (String)values.get(k);} public String getString(String k,String d){String v=getString(k);return v==null?d:v;}
 public void putLong(String k,long v){values.put(k,v);} public long getLong(String k){return getLong(k,0);} public long getLong(String k,long d){Object v=values.get(k);return v instanceof Number?((Number)v).longValue():d;}
 public void putBoolean(String k,boolean v){values.put(k,v);} public boolean getBoolean(String k){return getBoolean(k,false);} public boolean getBoolean(String k,boolean d){Object v=values.get(k);return v instanceof Boolean?(Boolean)v:d;}
 public boolean containsKey(String k){return values.containsKey(k);}
}
