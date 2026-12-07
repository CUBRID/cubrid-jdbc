/*
 * Copyright (c) 2016 CUBRID Corporation.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * - Redistributions of source code must retain the above copyright notice,
 *   this list of conditions and the following disclaimer.
 *
 * - Redistributions in binary form must reproduce the above copyright notice,
 *   this list of conditions and the following disclaimer in the documentation
 *   and/or other materials provided with the distribution.
 *
 * - Neither the name of the <ORGANIZATION> nor the names of its contributors
 *   may be used to endorse or promote products derived from this software without
 *   specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA,
 * OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY
 * OF SUCH DAMAGE.
 *
 */

package cubrid.jdbc.lb.sql;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * r9 m3: LB reads an identifier as the engine's lexer does, {@code ([a-zA-Z_#]|[\xc0-\xfe])
 * ([a-zA-Z_#0-9]|[\x80-\xfe])*} over the UTF-8 bytes (csql_lexer.l), and with one rule: a reader
 * that cut names on Java's letters ran a TO_RO assignment of {@code @a#b} on the read leg.
 */
public final class IdentifierRuleTest {
    private static final String[] SOURCE_ROOTS = {
        "src/jdbc/cubrid/jdbc/lb/sql",
        "cubrid-jdbc/src/jdbc/cubrid/jdbc/lb/sql",
        "../src/jdbc/cubrid/jdbc/lb/sql"
    };

    @Test
    public void everyCharacterIsAnIdentifierCharacterAsTheEngineReadsItsBytes() {
        final List<String> differ = new ArrayList<String>();
        for (char c = 0; c < Character.MIN_SURROGATE; c++) {
            assertSame(c, differ);
        }
        for (char c = (char) (Character.MAX_SURROGATE + 1); c != 0; c++) {
            assertSame(c, differ);
        }
        assertEquals("[]", differ.toString());
    }

    private static void assertSame(final char c, final List<String> differ) {
        final byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
        boolean start = isEngineStartByte(bytes[0] & 0xff);
        boolean part = true;
        for (int i = 0; i < bytes.length; i++) {
            part &= isEnginePartByte(bytes[i] & 0xff);
            if (i > 0) {
                start &= isEnginePartByte(bytes[i] & 0xff);
            }
        }
        if (start != KeywordSqlClassifier.isIdentifierStart(c)
                || part != KeywordSqlClassifier.isIdentifierPart(c)) {
            differ.add(Integer.toHexString(c));
        }
    }

    private static boolean isEngineStartByte(final int b) {
        return b >= 'a' && b <= 'z'
                || b >= 'A' && b <= 'Z'
                || b == '_'
                || b == '#'
                || b >= 0xc0 && b <= 0xfe;
    }

    private static boolean isEnginePartByte(final int b) {
        return isEngineStartByte(b) || b >= '0' && b <= '9' || b >= 0x80 && b <= 0xfe;
    }

    /** A reader with its own letter rule would cut names where the engine does not. */
    @Test
    public void noSqlReaderCutsNamesOnJavasLetters() throws IOException {
        final File[] files = sourceRoot().listFiles();
        assertTrue("no LB SQL sources found", files != null && files.length > 5);
        final List<String> found = new ArrayList<String>();
        for (File file : files) {
            if (!file.getName().endsWith(".java")) {
                continue;
            }
            int lineNo = 0;
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                lineNo++;
                final String code = line.trim();
                if (code.startsWith("*") || code.startsWith("//")) {
                    continue;
                }
                if (line.contains("Character.isLetter") || line.contains("isJavaIdentifier")) {
                    found.add(file.getName() + ":" + lineNo);
                }
            }
        }
        assertEquals("Java's letter rule is used in", "[]", found.toString());
    }

    private static File sourceRoot() {
        for (String candidate : SOURCE_ROOTS) {
            final File dir = new File(candidate);
            if (dir.isDirectory()) {
                return dir;
            }
        }
        throw new IllegalStateException(
                "LB SQL sources not found from " + new File(".").getAbsolutePath());
    }
}
