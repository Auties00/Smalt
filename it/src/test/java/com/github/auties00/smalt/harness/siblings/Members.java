package com.github.auties00.smalt.harness.siblings;

import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The answers of siblings to the same question.
 *
 * @param <T> what stands for a sibling
 */
final class Members<T> {
    private final CaseRun run;
    private final List<T> members;

    Members(CaseRun run, List<T> members) {
        this.run = run;
        this.members = members;
    }

    /** Puts a question to every sibling; an exception is an answer, named by its class. */
    private Map<String, String> ask(String name, Throwing.Function<T, String> question) throws Exception {
        var answers = new LinkedHashMap<String, String>();
        for (var member : members) {
            answers.put(member.toString(), answer(name, question, member));
        }
        return answers;
    }

    private String answer(String name, Throwing.Function<T, String> question, T member) throws Exception {
        try {
            return question.apply(member);
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception refused) {
            // what a caller did wrong has these three; anything else unchecked is a fault of the codec
            var meant = !(refused instanceof RuntimeException) || refused.getClass() == IllegalArgumentException.class
                    || refused.getClass() == IllegalStateException.class || refused.getClass()
                    == NullPointerException.class && name.startsWith("null-");
            run.expect(name + ".fault", meant, member + " gives " + refused);
            var type = refused.getClass().getName();
            return type.substring(type.lastIndexOf('.') + 1).replace("MediaException$", "").replace('$', '.');
        }
    }

    /**
     * States that every sibling gives an answer the shared interface documents; where they give different ones, the
     * answers go into the report too.
     *
     * @param rule the name of the rule
     * @param expected the documented answers
     * @param question the question
     */
    void require(String rule, List<String> expected, Throwing.Function<T, String> question) throws Exception {
        var answers = ask(rule, question);
        measure(rule, answers);
        var wrong = answers.entrySet().stream().filter(answer -> !expected.contains(answer.getValue())).toList();
        run.expect(rule, wrong.isEmpty(), wrong + ", documented: " + expected);
    }

    /** States that every sibling gives the same answer, whatever it is. */
    void same(String rule, Throwing.Function<T, String> question) throws Exception {
        var answers = ask(rule, question);
        run.measure(rule, answers);
        run.expect(rule, new TreeSet<>(answers.values()).size() == 1, "siblings differ: " + answers);
    }

    /** Puts an answer into the report where the siblings differ: whether that is right is for the owner to say. */
    void report(String name, Throwing.Function<T, String> question) throws Exception {
        measure(name, ask(name, question));
    }

    private void measure(String name, Map<String, String> answers) {
        run.measure((new TreeSet<>(answers.values()).size() == 1 ? "" : "report.") + name, answers);
    }
}
