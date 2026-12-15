package com.github.auties00.smalt.lint;

import com.sun.source.doctree.DocCommentTree;
import com.sun.source.doctree.DocTree;
import com.sun.source.doctree.ThrowsTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.DocTreePath;
import com.sun.source.util.DocTreeScanner;
import com.sun.source.util.DocTrees;
import jdk.javadoc.doclet.Doclet;
import jdk.javadoc.doclet.DocletEnvironment;
import jdk.javadoc.doclet.Reporter;

import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A doclet that checks that the {@code @throws} tags of every documented method and constructor agree with its
 * {@code throws} clause, in every package and at every access level, and fails the javadoc run when they do not.
 *
 * <p>The rules, for each method or constructor that has a doc comment:
 * <ul>
 *   <li>{@code throws-undocumented}: every checked exception of the {@code throws} clause (a type variable bounded by
 *       a checked exception included) has a {@code @throws} tag naming exactly that type;</li>
 *   <li>{@code throws-undeclared}: every {@code @throws} tag of a checked exception names a type the clause declares
 *       or a subtype of one;</li>
 *   <li>{@code throws-condition}: every {@code @throws} tag states the condition it is thrown in: its first
 *       sentence has an "if" clause (or one with "when", "whenever", "while", "unless", "once" or "always"), it is
 *       {@code {@inheritDoc}}, or it starts "as" and links the member whose conditions apply.</li>
 * </ul>
 * A method that overrides another, or whose comment holds {@code {@inheritDoc}}, inherits the tags of the method it
 * overrides for the exceptions of its own clause, so the first rule does not apply to it, as doclint's own
 * {@code missing} group does; the other two do. These are the agreement rules of doclint's {@code missing} and
 * {@code reference} groups for {@code @throws}, applied where doclint's {@code missing} group cannot be (it also
 * reports every undocumented private member), so that an internal comment that documents a method documents its
 * failures too.
 *
 * <p>The javadoc-check profile of the root pom runs it with {@code -doclet} and {@code -docletpath} over each module's
 * sources, private members included.
 */
public final class ThrowsDoclet implements Doclet {
    /** A word that opens a condition: "if", "when", "whenever", "while", "unless", "once" or "always". */
    private static final Pattern CONDITION = Pattern.compile("\\b(if|when|whenever|while|unless|once|always)\\b");

    private Reporter reporter;

    /**
     * Constructs the doclet; javadoc calls it.
     */
    public ThrowsDoclet() {
    }

    @Override
    public void init(Locale locale, Reporter reporter) {
        this.reporter = reporter;
    }

    @Override
    public String getName() {
        return "ThrowsDoclet";
    }

    @Override
    public Set<? extends Option> getSupportedOptions() {
        return Set.of();
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latest();
    }

    @Override
    public boolean run(DocletEnvironment environment) {
        var check = new Check(environment, reporter);
        for (var type : ElementFilter.typesIn(environment.getIncludedElements())) {
            check.type(type);
        }
        reporter.print(Diagnostic.Kind.NOTE, "throws agreement: " + check.methods + " documented methods and "
                + "constructors checked, " + check.findings + " findings; " + check.untagged + " undocumented exceptions "
                + "in comments without @throws outside the exported API");
        return check.findings == 0;
    }

    /** One run of the checks over the included types. */
    private static final class Check {
        private final DocletEnvironment environment;
        private final Reporter reporter;
        private final DocTrees trees;
        private final Types types;
        private final Elements elements;
        private final TypeMirror runtime;
        private final TypeMirror error;
        private final TypeMirror throwable;
        private int methods;
        private int findings;
        private int untagged;

        Check(DocletEnvironment environment, Reporter reporter) {
            this.environment = environment;
            this.reporter = reporter;
            this.trees = environment.getDocTrees();
            this.types = environment.getTypeUtils();
            this.elements = environment.getElementUtils();
            this.runtime = elements.getTypeElement("java.lang.RuntimeException").asType();
            this.error = elements.getTypeElement("java.lang.Error").asType();
            this.throwable = elements.getTypeElement("java.lang.Throwable").asType();
        }

        void type(TypeElement type) {
            for (var member : type.getEnclosedElements()) {
                if (member instanceof ExecutableElement executable && environment.isIncluded(executable)) {
                    executable(executable);
                }
            }
        }

        private void executable(ExecutableElement executable) {
            var comment = trees.getDocCommentTree(executable);
            if (comment == null) {
                return;
            }
            methods++;
            var path = trees.getPath(executable);
            var commentPath = new DocTreePath(path, comment);
            var declared = executable.getThrownTypes();
            var spelled = spelling(path.getLeaf(), declared);
            var documented = new ArrayList<TypeMirror>();
            for (var tag : comment.getBlockTags()) {
                if (!(tag instanceof ThrowsTree tags)) {
                    continue;
                }
                var tagPath = new DocTreePath(commentPath, tags);
                var element = trees.getElement(new DocTreePath(tagPath, tags.getExceptionName()));
                if (element == null) {
                    continue; // an unresolved name is doclint's reference error
                }
                var thrown = element.asType();
                documented.add(thrown);
                if (checked(thrown) && declared.stream().noneMatch(type -> types.isSubtype(thrown, type))) {
                    report(tagPath, "throws-undeclared", "@throws " + tags.getExceptionName()
                            + " names a checked exception the throws clause does not declare (it declares "
                            + String.join(", ", spelled) + ")");
                }
                if (!condition(tags)) {
                    report(tagPath, "throws-condition", "@throws " + tags.getExceptionName()
                            + " does not state its condition with an \"if\" clause");
                }
            }
            if (overrides(executable) || inheritsDoc(comment)) {
                return;
            }
            var api = exported(executable);
            var tagged = comment.getBlockTags().stream().anyMatch(ThrowsTree.class::isInstance);
            var missing = new ArrayList<String>();
            for (var index = 0; index < declared.size(); index++) {
                var type = declared.get(index);
                if (checked(type) && documented.stream().noneMatch(tag -> types.isSameType(tag, type))) {
                    missing.add(spelled.get(index));
                }
            }
            if (missing.isEmpty()) {
                return;
            }
            if (api || tagged) {
                // one diagnostic per comment: javadoc reports a single diagnostic at a position
                report(commentPath, "throws-undocumented", "no @throws for " + String.join(", ", missing)
                        + ", which the throws clause declares");
            } else {
                untagged += missing.size();
            }
        }

        /**
         * Returns whether a method or constructor is part of the exported API: public or protected, in public or
         * protected types, of a package its module exports to every module.
         */
        private boolean exported(ExecutableElement executable) {
            for (Element element = executable; element instanceof ExecutableElement || element instanceof TypeElement;
                 element = element.getEnclosingElement()) {
                var modifiers = element.getModifiers();
                if (!modifiers.contains(Modifier.PUBLIC) && !modifiers.contains(Modifier.PROTECTED)) {
                    return false;
                }
            }
            var pack = elements.getPackageOf(executable);
            var module = elements.getModuleOf(executable);
            if (module == null || module.isUnnamed()) {
                return true;
            }
            for (var exports : ElementFilter.exportsIn(module.getDirectives())) {
                if (exports.getPackage().equals(pack) && exports.getTargetModules() == null) {
                    return true;
                }
            }
            return false;
        }

        /** Returns the types of a throws clause as its source spells them, or as types where it has none. */
        private static List<String> spelling(Tree declaration, List<? extends TypeMirror> declared) {
            var spelled = new ArrayList<String>();
            if (declaration instanceof MethodTree method && method.getThrows().size() == declared.size()) {
                for (var thrown : method.getThrows()) {
                    spelled.add(thrown.toString());
                }
            } else {
                for (var type : declared) {
                    spelled.add(type.toString());
                }
            }
            return spelled;
        }

        private boolean checked(TypeMirror type) {
            return types.isSubtype(type, throwable) && !types.isSubtype(type, runtime)
                    && !types.isSubtype(type, error);
        }

        private static boolean condition(ThrowsTree tag) {
            var text = new StringBuilder();
            for (var part : tag.getDescription()) {
                text.append(part);
            }
            var description = tag.getDescription();
            if (!description.isEmpty() && description.getFirst().getKind() == DocTree.Kind.INHERIT_DOC) {
                return true;
            }
            var condition = text.toString().strip();
            if (condition.startsWith("as ")) {
                return true; // the conditions of another member, which it links
            }
            return CONDITION.matcher(condition.split("\\.(\\s|$)", 2)[0]).find();
        }

        private boolean overrides(ExecutableElement executable) {
            if (executable.getKind() != javax.lang.model.element.ElementKind.METHOD
                    || !(executable.getEnclosingElement() instanceof TypeElement owner)) {
                return false;
            }
            var seen = new HashSet<Element>();
            var pending = new ArrayList<TypeMirror>(types.directSupertypes(owner.asType()));
            while (!pending.isEmpty()) {
                var next = pending.removeLast();
                if (next.getKind() != TypeKind.DECLARED || !seen.add(((DeclaredType) next).asElement())) {
                    continue;
                }
                var supertype = (TypeElement) ((DeclaredType) next).asElement();
                for (var method : ElementFilter.methodsIn(supertype.getEnclosedElements())) {
                    if (elements.overrides(executable, method, owner)) {
                        return true;
                    }
                }
                pending.addAll(types.directSupertypes(next));
            }
            return false;
        }

        private static boolean inheritsDoc(DocCommentTree comment) {
            var found = new boolean[1];
            new DocTreeScanner<Void, Void>() {
                @Override
                public Void visitInheritDoc(com.sun.source.doctree.InheritDocTree node, Void unused) {
                    found[0] = true;
                    return null;
                }
            }.scan(comment, null);
            return found[0];
        }

        private void report(DocTreePath path, String rule, String message) {
            findings++;
            reporter.print(Diagnostic.Kind.ERROR, path, "[" + rule + "] " + message);
        }
    }
}
