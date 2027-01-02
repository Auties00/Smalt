"""Lets the test kit of the copy tell the switch which case runs, which corpus file it made, and how long a case took."""
import os
p=os.environ['KIT']+'/core/src/test/java/com/github/auties00/smalt/testkit/harness/'; M='com.github.auties00.smalt.mut.M'
def edit(f,pairs):
    s=open(p+f,encoding='utf8').read()
    for a,b in pairs:
        assert s.count(a)>=1,(f,a); s=s.replace(a,b,1)
    open(p+f,'w',encoding='utf8',newline='\n').write(s)
edit('Check.java',[('        Throwable failure = null;\n',f'        Throwable failure = null;\n        var started = System.nanoTime();\n        {M}.at(name + "|" + id);\n'),
 ('        var line = new LinkedHashMap<String, Object>();',f'        {M}.at("between");\n        var line = new LinkedHashMap<String, Object>();'),
 ('        line.putAll(run.result());','        line.putAll(run.result());\n        line.put("ms", (System.nanoTime() - started) / 1000000);')])
edit('Corpus.java',[('        var known = FILES.get(recipe);',f'        {M}.note(hash(identity(recipe)));\n        var known = FILES.get(recipe);'),
 ('        try {\n            switch (recipe) {',f'        var before = {M}.at("corpus|" + hash(identity(recipe)));\n        try {{\n            switch (recipe) {{'),
 ('        } finally {\n            Files.deleteIfExists(temporary);',f'        }} finally {{\n            {M}.at(before);\n            Files.deleteIfExists(temporary);'),
 ('        return text.toString();\n    }',f'        if (recipe instanceof Recipe.Code && List.of({M}.FILES.split(",")).contains(hash(text.toString()))) {{\n            text.append("-changed-").append({M}.ON);\n        }}\n        return text.toString();\n    }}')])
