/**
 * Copyright (C) 2014 SignalFuse, Inc.
 */
package com.github.dockerjava.core;

import com.github.dockerjava.core.exception.GoLangFileMatchException;
import org.apache.commons.io.FilenameUtils;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.IOException;

@RunWith(Parameterized.class)
public class GoLangFileMatchTest {


    @Parameterized.Parameters
    public static Object[][] getTestData() {
        return new Object[][] {new Object[] {new MatchTestCase("", "abc", false, false)},
                new Object[] {new MatchTestCase("abc", "abc", true, false)},
                new Object[] {new MatchTestCase("*", "abc", true, false)},
                new Object[] {new MatchTestCase("*c", "abc", true, false)},
                new Object[] {new MatchTestCase("a*", "a", true, false)},
                new Object[] {new MatchTestCase("a*", "abc", true, false)},
                new Object[] {new MatchTestCase("a*", "ab/c", true, false)},
                new Object[] {new MatchTestCase("a*/b", "abc/b", true, false)},
                new Object[] {new MatchTestCase("a*/b", "a/c/b", false, false)},
                new Object[] {new MatchTestCase("a*b*c*d*e*/f", "axbxcxdxe/f", true, false)},
                new Object[] {new MatchTestCase("a*b*c*d*e*/f", "axbxcxdxexxx/f", true, false)},
                new Object[] {new MatchTestCase("a*b*c*d*e*/f", "axbxcxdxe/xxx/f", false, false)},
                new Object[] {new MatchTestCase("a*b*c*d*e*/f", "axbxcxdxexxx/fff", false, false)},
                new Object[] {new MatchTestCase("a*b?c*x", "abxbbxdbxebxczzx", true, false)},
                new Object[] {new MatchTestCase("a*b?c*x", "abxbbxdbxebxczzy", false, false)},
                new Object[] {new MatchTestCase("ab[c]", "abc", true, false)},
                new Object[] {new MatchTestCase("ab[b-d]", "abc", true, false)},
                new Object[] {new MatchTestCase("ab[e-g]", "abc", false, false)},
                new Object[] {new MatchTestCase("ab[^c]", "abc", false, false)},
                new Object[] {new MatchTestCase("ab[^b-d]", "abc", false, false)},
                new Object[] {new MatchTestCase("ab[^e-g]", "abc", true, false)},
                new Object[] {new MatchTestCase("a\\*b", "a*b", true, false)},
                new Object[] {new MatchTestCase("a\\*b", "ab", false, false)},
                new Object[] {new MatchTestCase("a?b", "a☺b", true, false)},
                new Object[] {new MatchTestCase("a[^a]b", "a☺b", true, false)},
                new Object[] {new MatchTestCase("a???b", "a☺b", false, false)},
                new Object[] {new MatchTestCase("a[^a][^a][^a]b", "a☺b", false, false)},
                new Object[] {new MatchTestCase("[a-ζ]*", "α", true, false)},
                new Object[] {new MatchTestCase("*[a-ζ]", "A", false, false)},
                new Object[] {new MatchTestCase("a?b", "a/b", false, false)},
                new Object[] {new MatchTestCase("a*b", "a/b", false, false)},
                new Object[] {new MatchTestCase("[\\]a]", "]", true, false)},
                new Object[] {new MatchTestCase("[\\-]", "-", true, false)},
                new Object[] {new MatchTestCase("[x\\-]", "x", true, false)},
                new Object[] {new MatchTestCase("[x\\-]", "-", true, false)},
                new Object[] {new MatchTestCase("[x\\-]", "z", false, false)},
                new Object[] {new MatchTestCase("[\\-x]", "x", true, false)},
                new Object[] {new MatchTestCase("[\\-x]", "-", true, false)},
                new Object[] {new MatchTestCase("[\\-x]", "a", false, false)},
                new Object[] {new MatchTestCase("[]a]", "]", false, true)},
                new Object[] {new MatchTestCase("[-]", "-", false, true)},
                new Object[] {new MatchTestCase("[x-]", "x", false, true)},
                new Object[] {new MatchTestCase("[x-]", "-", false, true)},
                new Object[] {new MatchTestCase("[x-]", "z", false, true)},
                new Object[] {new MatchTestCase("[-x]", "x", false, true)},
                new Object[] {new MatchTestCase("[-x]", "-", false, true)},
                new Object[] {new MatchTestCase("[-x]", "a", false, true)},
                new Object[] {new MatchTestCase("\\", "a", false, true)},
                new Object[] {new MatchTestCase("[a-b-c]", "a", false, true)},
                new Object[] {new MatchTestCase("[", "a", false, true)},
                new Object[] {new MatchTestCase("[^", "a", false, true)},
                new Object[] {new MatchTestCase("[^bc", "a", false, true)},
                new Object[] {new MatchTestCase("a[", "a", false, true)},
                new Object[] {new MatchTestCase("a[", "ab", false, true)},
                new Object[] {new MatchTestCase("*x", "xxx", true, false)},
                new Object[] {new MatchTestCase("a", "a/b/c", true, false)},
                new Object[] {new MatchTestCase("*/b", "a/b/c", true, false)},
                new Object[] {new MatchTestCase("**/b/*/d", "a/b/c/d", true, false)},
                new Object[] {new MatchTestCase("**/c", "a/b/c", true, false)},
                new Object[] {new MatchTestCase("**", "file", true, false)},
                new Object[] {new MatchTestCase("**/", "dir/file", true, false)},
                new Object[] {new MatchTestCase("**/**", "dir/file", true, false)},
                new Object[] {new MatchTestCase("dir/**", "dir/dir2/file", true, false)},
                new Object[] {new MatchTestCase("dir/**", "file", false, false)},
                new Object[] {new MatchTestCase("**/file", "file", true, false)},
                new Object[] {new MatchTestCase("**/file", "dir/dir/file", true, false)},
                new Object[] {new MatchTestCase("**/file", "dir/myfile", false, false)},
                new Object[] {new MatchTestCase("**/dir", "dir/file", true, false)},
                new Object[] {new MatchTestCase("**/foo/bar", "foo/bar", true, false)},
                new Object[] {new MatchTestCase("**/foo/bar", "a/foo/bar", true, false)},
                new Object[] {new MatchTestCase("**/*.txt", "file.txt", true, false)},
                new Object[] {new MatchTestCase("**/**/*.txt", "file.txt", true, false)},
                new Object[] {new MatchTestCase("**/**/*.txt", "dir/dir/file.txt", true, false)},
                new Object[] {new MatchTestCase("**/.foo", "bar.foo", false, false)},
                new Object[] {new MatchTestCase("**file", "myfile", true, false)},
                new Object[] {new MatchTestCase("**file", "dir/myfile", true, false)},
                new Object[] {new MatchTestCase("**.log", "app.log", true, false)},
                new Object[] {new MatchTestCase("**.log", "dir/app.log", true, false)},
                new Object[] {new MatchTestCase("**.log", "app.log.bak", false, false)},
                new Object[] {new MatchTestCase("**/file", "myfile", false, false)},
                new Object[] {new MatchTestCase("**/**/**/**/**/**/**/**/**/**/missing", "a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p", false, false)},
                new Object[] {new MatchTestCase("**file", "dir/dir/file", true, false)},
                new Object[] {new MatchTestCase("a**/*.txt", "a/file.txt", true, false)},
                new Object[] {new MatchTestCase("a**/*.txt", "a/dir/dir/file.txt", true, false)},
                new Object[] {new MatchTestCase("a/*.txt", "a/dir/file.txt", false, false)},
                new Object[] {new MatchTestCase("a/**/b", "a/b", true, false)},
                new Object[] {new MatchTestCase("a/**/b", "a/x/y/b", true, false)},
                new Object[] {new MatchTestCase("a/**/b", "ab", false, false)}};
    }

    @Parameterized.Parameter
    public MatchTestCase testCase;

    @Test
    public void testMatch() {
        String pattern = testCase.pattern;
        String s = testCase.s;
        if (GoLangFileMatch.IS_WINDOWS) {
            if (pattern.indexOf('\\') >= 0) {
                // no escape allowed on windows.
                return;
            }
            pattern = FilenameUtils.normalize(pattern);
            s = FilenameUtils.normalize(s);
        }
        try {
            Boolean matched = GoLangFileMatch.match(pattern, s);
            if (testCase.expectException) {
                fail("Expected GoFileMatchException");
            }
            assertEquals(testCase.toString(), testCase.matches, matched);
        } catch (GoLangFileMatchException e) {
            if (!testCase.expectException) {
                throw e;
            }
        }
    }

    private final static class MatchTestCase {
        private final String pattern;

        private final String s;

        private final Boolean matches;

        private final Boolean expectException;

        public MatchTestCase(String pattern, String s, Boolean matches, Boolean expectException) {
            super();
            this.pattern = pattern;
            this.s = s;
            this.matches = matches;
            this.expectException = expectException;
        }

        @Override
        public String toString() {
            return "MatchTestCase [pattern=" + pattern + ", s=" + s + ", matches=" + matches + ", expectException="
                    + expectException + "]";
        }
    }

}
