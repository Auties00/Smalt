import org.junit.platform.launcher.*;import org.junit.platform.launcher.core.*;import org.junit.platform.engine.discovery.*;import java.nio.file.*;import java.util.*;import static org.junit.platform.launcher.TagFilter.*;
public class Run{public static void main(String[] a){System.out.println("pid "+ProcessHandle.current().pid());var roots=new HashSet<Path>();for(var r:a[0].split(","))roots.add(Path.of(r).toAbsolutePath());
 var q=LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClasspathRoots(roots)).filters(includeTags(a[1].split(",")),EngineFilter.includeEngines("junit-jupiter")).build();
 var l=LauncherFactory.create(LauncherConfig.builder().enableTestEngineAutoRegistration(true).build());int[] n=new int[3];
 l.execute(q,new TestExecutionListener(){public void executionFinished(TestIdentifier t,org.junit.platform.engine.TestExecutionResult r){if(t.isTest())n[r.getStatus().ordinal()]++;else if(r.getStatus().ordinal()==2)r.getThrowable().ifPresent(x->System.out.println("CONTAINER "+t.getDisplayName()+" "+x));}});
 System.out.println("done "+n[0]+" ok "+n[1]+" aborted "+n[2]+" failed");System.exit(0);}}
