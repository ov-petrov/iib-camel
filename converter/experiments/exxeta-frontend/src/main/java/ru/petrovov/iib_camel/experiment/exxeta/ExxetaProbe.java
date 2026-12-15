package ru.petrovov.iib_camel.experiment.exxeta;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;

import com.exxeta.iss.sonar.esql.api.tree.IndexTree;
import com.exxeta.iss.sonar.esql.api.tree.RoutineDeclarationTree;
import com.exxeta.iss.sonar.esql.api.tree.Tree;
import com.exxeta.iss.sonar.esql.api.tree.function.SelectFunctionTree;
import com.exxeta.iss.sonar.esql.api.tree.lexical.SyntaxToken;
import com.exxeta.iss.sonar.esql.api.tree.statement.CreateStatementTree;
import com.exxeta.iss.sonar.esql.api.tree.statement.DeclareStatementTree;
import com.exxeta.iss.sonar.esql.api.tree.statement.SetStatementTree;
import com.exxeta.iss.sonar.esql.parser.EsqlParser;
import com.exxeta.iss.sonar.esql.tree.impl.EsqlTree;
import com.sonar.sslr.api.RecognitionException;

public final class ExxetaProbe {

    private record Finding(String kind, SyntaxToken token, int endLine) {
    }

    private ExxetaProbe() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            err.println("Usage: java -jar exxeta-frontend-pilot-jar-with-dependencies.jar INPUT.esql [...]");
            return 2;
        }
        int status = 0;
        for (String arg : args) {
            Path input = Path.of(arg);
            out.printf("FILE %s%n", input.getFileName());
            try {
                String source = Files.readString(input, StandardCharsets.UTF_8);
                if (source.startsWith("\uFEFF")) {
                    source = source.substring(1);
                }
                report(new EsqlParser().parse(source), out);
            } catch (RecognitionException e) {
                out.printf("PARSE_ERROR line=%d; no partial tree returned%n", e.getLine());
                status = Math.max(status, 1);
            } catch (IOException e) {
                out.println("INPUT_ERROR; check UTF-8 encoding and file access");
                status = Math.max(status, 2);
            } catch (RuntimeException e) {
                out.printf("PROBE_ERROR %s%n", e.getClass().getSimpleName());
                status = Math.max(status, 2);
            }
        }
        return status;
    }

    private static void report(Tree root, PrintStream out) {
        var stack = new ArrayDeque<Tree>();
        var findings = new ArrayList<Finding>();
        stack.push(root);
        while (!stack.isEmpty()) {
            var node = stack.pop();
            if (node instanceof EsqlTree implementation && implementation.isLeaf()) {
                continue;
            }
            var feature = feature(node);
            if (feature != null) {
                var start = node.firstToken();
                var end = node.lastToken();
                findings.add(new Finding(feature, start, end == null ? start.line() : end.endLine()));
            }
            var children = node.childrenStream().filter(Objects::nonNull).toList();
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.push(children.get(i));
            }
        }

        findings.sort(Comparator.comparingInt((Finding finding) -> finding.token().line())
                .thenComparingInt(finding -> finding.token().column()));
        out.printf("PARSED; %d selected syntax nodes%n", findings.size());
        for (var finding : findings) {
            out.printf("%d:%d %s%s%n", finding.token().line(), finding.token().column() + 1, finding.kind(),
                    finding.endLine() > finding.token().line() ? " endLine=" + finding.endLine() : "");
        }
    }

    private static String feature(Tree node) {
        if (node instanceof RoutineDeclarationTree routine) {
            String type = word(routine.routineType());
            return "FUNCTION".equals(type) ? "FUNCTION" : "PROCEDURE".equals(type) ? "PROCEDURE" : "ROUTINE";
        }
        if (node instanceof DeclareStatementTree declaration) {
            var type = declaration.dataType();
            String name = type == null ? "" : word(type.dataType());
            return switch (name) {
                case "ROW", "REFERENCE", "CHAR", "CHARACTER", "INTEGER" -> "DECLARE_" + name;
                default -> "DECLARE";
            };
        }
        if (node instanceof CreateStatementTree create && create.asKeyword() != null) {
            return "CREATE_AS";
        }
        if (node instanceof SetStatementTree set) {
            return "VALUE".equals(word(set.type())) ? "SET_VALUE" : "SET";
        }
        if (node instanceof SelectFunctionTree select) {
            String where = select.whereClause() == null ? "" : " where";
            var from = select.fromClause();
            if (from != null) {
                for (int i = 0; i < from.aliasedFieldReferences().size(); i++) {
                    var item = from.aliasedFieldReferences().get(i);
                    var field = item == null ? null : item.fieldRefernce();
                    if (field != null && "DATABASE".equals(word(field.firstToken()))) {
                        return "SELECT_DATABASE" + where;
                    }
                }
            }
            return "SELECT" + where;
        }
        if (node instanceof IndexTree) {
            return "INDEX";
        }
        if (node.is(Tree.Kind.CALL_STATEMENT)) {
            return "CALL";
        }
        if (node.is(Tree.Kind.FOR_STATEMENT)) {
            return "FOR";
        }
        if (node.is(Tree.Kind.REPEAT_STATEMENT)) {
            return "REPEAT";
        }
        if (node.is(Tree.Kind.IF_STATEMENT)) {
            return "IF";
        }
        if (node.is(Tree.Kind.SUBSTRING_FUNCTION)) {
            return "SUBSTRING";
        }
        if (node.is(Tree.Kind.TRIM_FUNCTION)) {
            return "TRIM";
        }
        return null;
    }

    private static String word(SyntaxToken token) {
        return token == null ? "" : token.text().toUpperCase(Locale.ROOT);
    }
}
