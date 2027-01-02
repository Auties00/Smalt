package com.github.auties00.smalt.harness.structured;
import com.github.auties00.smalt.mut.M;import com.github.auties00.smalt.testkit.harness.Json;import java.nio.file.*;import java.util.*;
/** args: base list out | mut plan list out. plan: id TAB line numbers TAB files */
public class ListLoop{public static void main(String[] a)throws Exception{var lines=Files.readAllLines(Path.of(a[a.length-2]));var out=Path.of(a[a.length-1]);
 if(a[0].equals("base"))for(int k=0;k<lines.size();k++){M.at("list|"+k);one(out,-1,k,lines.get(k));}
 else{var fm=Class.forName("com.github.auties00.smalt.testkit.harness.Corpus").getDeclaredField("FILES");fm.setAccessible(true);var done=new HashSet<String>();if(Files.exists(out))for(var l:Files.readAllLines(out))done.add(l.substring(0,l.indexOf('\t')));
  for(var l:Files.readAllLines(Path.of(a[1]))){var p=l.split("\t",-1);if(done.contains(p[0]))continue;((Map<?,?>)fm.get(null)).clear();M.FILES=p[2];M.ON=Integer.parseInt(p[0]);M.REACHED=false;
   for(var n:p[1].split(",")){var t=new Thread(()->{try{one(out,M.ON,Integer.parseInt(n),lines.get(Integer.parseInt(n)));}catch(Exception e){e.printStackTrace();}});t.setDaemon(true);t.start();t.join(600000);if(t.isAlive()){app(out,M.ON+"\t"+n+"\tHANG\t");System.exit(3);}}
   M.ON=-1;}}
 System.exit(0);}
 static synchronized void app(Path out,String s)throws Exception{Files.writeString(out,s+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);}
 static void one(Path out,int id,int k,String text)throws Exception{long t0=System.nanoTime();String r;var f=new ArrayList<String>();try{var t=Structured.run(Description.parse(text.replace('|','\n')),true);for(var x:t.failures())f.add(x.signature()+" :: "+x.message().lines().findFirst().orElse(""));r="ok rules="+t.rules()+" skips="+t.skips().size();}catch(Throwable e){r="refused "+e.getClass().getSimpleName();}
  app(out,id+"\t"+k+"\t"+r+" ms="+(System.nanoTime()-t0)/1000000+"\t"+Json.write(Map.of("f",f)));}}
