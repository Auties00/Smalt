import com.sun.source.tree.*;import com.sun.source.util.*;import javax.tools.*;import javax.lang.model.type.*;import javax.lang.model.element.*;
import java.nio.file.*;import java.util.*;
/** args: module, build dir, first id, module path. Picks one place per drawn line until the quota is full, edits the sources. */
public class Mutate{
 record C(long s,long e,String kind,String wrap,String src){}
 public static void main(String[] a)throws Exception{
  var mod=a[0];var base=Path.of(a[1]);int id=Integer.parseInt(a[2]);var sites=new ArrayList<String[]>();int quota=0;
  for(var l:Files.readAllLines(Path.of("sites.tsv"))){var p=l.split("\t");if(p[0].equals(mod)){sites.add(p);quota=Integer.parseInt(p[4]);}}
  var tool=ToolProvider.getSystemJavaCompiler();var fm=tool.getStandardFileManager(null,null,null);
  var files=new ArrayList<Path>();for(var d:new String[]{"src/main/java","target/generated-sources"}){var r=base.resolve(mod).resolve(d);if(Files.isDirectory(r))try(var s=Files.walk(r)){s.filter(x->x.toString().endsWith(".java")).forEach(files::add);}}
  var opt=new ArrayList<>(List.of("--release","26","-proc:none","-nowarn","-d",Files.createTempDirectory(Path.of("."),"x").toString()));if(!a[3].isBlank())opt.addAll(List.of("--module-path",a[3]));
  var diag=new DiagnosticCollector<JavaFileObject>();
  var task=(JavacTask)tool.getTask(null,fm,diag,opt,null,fm.getJavaFileObjectsFromPaths(files));
  var units=new ArrayList<CompilationUnitTree>();task.parse().forEach(units::add);task.analyze();
  diag.getDiagnostics().stream().filter(x->x.getKind()==Diagnostic.Kind.ERROR).limit(5).forEach(System.err::println);
  var trees=Trees.instance(task);var sp=trees.getSourcePositions();var types=task.getTypes();
  var byFile=new HashMap<String,CompilationUnitTree>();for(var u:units){var p=Path.of(u.getSourceFile().toUri()).toString().replace('\\','/');byFile.put(p.substring(p.indexOf("com/github")<0?0:p.indexOf("com/github")),u);}
  var edits=new HashMap<String,List<Object[]>>();int got=0,skipped=0;var out=new StringBuilder();
  for(var s:sites){if(got==quota)break;var u=byFile.get(s[1]);int line=Integer.parseInt(s[2]);if(u==null){System.err.println("no unit "+s[1]);continue;}
   var text=u.getSourceFile().getCharContent(true).toString();var lm=u.getLineMap();var cs=new ArrayList<C>();
   new TreePathScanner<Void,Void>(){
    boolean forUpd=false;
    @Override public Void visitForLoop(ForLoopTree f,Void v){scan(f.getInitializer(),v);scan(f.getStatement(),v);return null;}
    @Override public Void visitWhileLoop(WhileLoopTree w,Void v){scan(w.getStatement(),v);return null;}
    @Override public Void visitDoWhileLoop(DoWhileLoopTree w,Void v){scan(w.getStatement(),v);return null;}
    @Override public Void visitAnnotation(AnnotationTree t,Void v){return null;}
    @Override public Void visitCase(CaseTree c,Void v){if(c.getBody()!=null)scan(c.getBody(),v);else scan(c.getStatements(),v);return null;}
    @Override public Void visitExpressionStatement(ExpressionStatementTree t,Void v){long b=sp.getStartPosition(u,t),e=sp.getEndPosition(u,t);
      if(lm.getLineNumber(b)==line){var x=t.getExpression();boolean ctor=x instanceof MethodInvocationTree m&&(m.getMethodSelect().toString().equals("super")||m.getMethodSelect().toString().equals("this"));
        if(x instanceof MethodInvocationTree&&!ctor)cs.add(new C(b,e,"skip-call","if ("+M+".keep(%d)) { # }",text.substring((int)b,(int)e)));
        if(x instanceof UnaryTree||x instanceof CompoundAssignmentTree)cs.add(new C(b,e,"skip-update","if ("+M+".keep(%d)) { # }",text.substring((int)b,(int)e)));}
      return super.visitExpressionStatement(t,v);}
    @Override public Void scan(Tree t,Void v){if(t instanceof ExpressionTree x&&!(x instanceof AssignmentTree)&&!(x instanceof AnnotationTree)){
      long b=sp.getStartPosition(u,t),e=sp.getEndPosition(u,t);var par=getCurrentPath()==null?null:getCurrentPath().getLeaf();
      if(b>=0&&e>b&&lm.getLineNumber(b)==line&&ok(x,par)){var path=new TreePath(getCurrentPath(),t);var ty=trees.getTypeMirror(path);if(ty!=null&&ty.getKind().isPrimitive()){
        boolean lit=x instanceof LiteralTree;boolean narrow=narrow(par,path);
        if(!(narrow&&ty.getKind()==TypeKind.INT)){var k=ty.getKind()==TypeKind.BOOLEAN?"negate":"change";cs.add(new C(b,e,k,M+(ty.getKind()==TypeKind.BOOLEAN?".not":".change")+"(%d, #)",text.substring((int)b,(int)e)));}}}}
      return super.scan(t,v);}
    boolean narrow(Tree par,TreePath p){TypeMirror t=null;if(par instanceof VariableTree||par instanceof AssignmentTree)t=trees.getTypeMirror(p.getParentPath());if(par instanceof ReturnTree||par instanceof NewArrayTree||par instanceof ConditionalExpressionTree||par instanceof ParenthesizedTree||par instanceof YieldTree||par instanceof MemberReferenceTree)return true&&trees.getTypeMirror(p).getKind()==TypeKind.INT&&p.getLeaf() instanceof LiteralTree;
      return t!=null&&(t.getKind()==TypeKind.BYTE||t.getKind()==TypeKind.SHORT||t.getKind()==TypeKind.CHAR);}
    boolean ok(ExpressionTree x,Tree par){if(par==null)return false;if(x instanceof ParenthesizedTree)return false;
      if(par instanceof UnaryTree un&&(un.getKind().name().contains("CREMENT")))return false;
      if(par instanceof AssignmentTree as&&as.getVariable()==x)return false;if(par instanceof CompoundAssignmentTree ca&&ca.getVariable()==x)return false;
      if(par instanceof ExpressionStatementTree)return false;if(par instanceof MemberSelectTree)return false;if(par instanceof PrimitiveTypeTree)return false;
      if(x instanceof PrimitiveTypeTree)return false;
      if(par instanceof LambdaExpressionTree)return true;
      if(par instanceof VariableTree vt&&vt.getModifiers().getFlags().contains(Modifier.FINAL)&&vt.getModifiers().getFlags().contains(Modifier.STATIC))return true;return !(par instanceof AnnotationTree);}
   }.scan(u,null);
   // the line may be a part of a longer expression; a place must not overlap one that is taken
   var ed=edits.computeIfAbsent(s[1],_->new ArrayList<>());cs.removeIf(c->ed.stream().anyMatch(o->c.s<(long)o[1]&&(long)o[0]<c.e));
   if(cs.isEmpty()){skipped++;out.append("-1\t"+mod+"\t"+s[1]+"\t"+line+"\t"+s[3]+"\tnone\t\n");continue;}
   var r=new Random(line*31L+s[1].hashCode());var c=cs.get(r.nextInt(cs.size()));
   ed.add(new Object[]{c.s,c.e,String.format(c.wrap.replace("#","\u0001"),id).replace("\u0001",c.src)});
   out.append(id+"\t"+mod+"\t"+s[1]+"\t"+line+"\t"+s[3]+"\t"+c.kind+"\t"+c.src.replaceAll("\\s+"," ")+"\n");id++;got++;}
  for(var e:edits.entrySet()){if(e.getValue().isEmpty())continue;var u=byFile.get(e.getKey());var t=new StringBuilder(u.getSourceFile().getCharContent(true));e.getValue().sort((x,y)->Long.compare((long)y[0],(long)x[0]));for(var o:e.getValue())t.replace((int)(long)o[0],(int)(long)o[1],(String)o[2]);Files.writeString(Path.of(u.getSourceFile().toUri()),t);}
  Files.writeString(Path.of("mutants-"+mod+".tsv"),out);System.out.println(mod+" got "+got+" lines without a place "+skipped);
 }
 static final String M="com.github.auties00.smalt.mut.M";
}
