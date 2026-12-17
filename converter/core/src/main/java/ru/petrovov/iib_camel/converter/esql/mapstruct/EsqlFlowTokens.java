package ru.petrovov.iib_camel.converter.esql.mapstruct;

import java.util.ArrayList;
import java.util.List;

final class EsqlFlowTokens {

    record Token(String text, int start, int end, int line, int column) {

        Failure error(String reason) {
            return new Failure(this, reason);
        }
    }

    static final class Failure extends IllegalArgumentException {
        private final Token location;

        Failure(Token location, String reason) {
            super("ESQL %d:%d: %s".formatted(location.line(), location.column(), reason));
            this.location = location;
        }

        Token location() {
            return location;
        }
    }

    private final String source;
    private int index;
    private int line = 1;
    private int column = 1;

    EsqlFlowTokens(String source) {
        this.source = source;
        this.index = source.startsWith("\uFEFF") ? 1 : 0;
    }

    List<Token> scan() {
        var tokens = new ArrayList<Token>();
        while (index < source.length()) {
            var c = source.charAt(index);
            var position = new Token("", index, index, line, column);
            if (Character.isWhitespace(c)) {
                advance();
            } else if (at("--")) {
                while (index < source.length() && !at("\r") && !at("\n")) {
                    advance();
                }
            } else if (at("/*!{")) {
                throw position.error("executable comments cannot be projected");
            } else if (at("/*")) {
                advance();
                advance();
                while (index < source.length() && !at("*/")) {
                    advance();
                }
                if (!at("*/")) {
                    throw position.error("unterminated block comment");
                }
                advance();
                advance();
            } else {
                advance();
                if (c == '\'' || c == '"') {
                    quoted(c, position);
                } else if (word(c)) {
                    while (index < source.length() && word(source.charAt(index))) {
                        advance();
                    }
                }
                tokens.add(new Token(source.substring(position.start(), index), position.start(), index,
                        position.line(), position.column()));
            }
        }
        tokens.add(new Token("", index, index, line, column));
        return tokens;
    }

    private void quoted(char delimiter, Token position) {
        while (index < source.length()) {
            char next = source.charAt(index);
            advance();
            if (next == delimiter) {
                if (index == source.length() || source.charAt(index) != delimiter) {
                    return;
                }
                advance();
            }
        }
        throw position.error("unterminated quoted name or string literal");
    }

    private boolean at(String text) {
        return source.startsWith(text, index);
    }

    private static boolean word(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private void advance() {
        char c = source.charAt(index++);
        if (c == '\r' || c == '\n') {
            if (c == '\r' && at("\n")) {
                index++;
            }
            line++;
            column = 1;
        } else {
            column++;
        }
    }
}
