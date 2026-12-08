/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, 5th Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Vectorize ordinary Java array accesses and preserve volatile reads
 * @requires os.arch=="amd64" | os.arch=="x86_64"
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.TestAutoVectorization::kernel*
 *      -XX:+JeandleDumpIR -XX:JeandleDumpDirectory=vector-on
 *      compiler.jeandle.TestAutoVectorization vector-on
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.TestAutoVectorization::kernel*
 *      -XX:JeandleLLVMOptions=-vectorize-atomic-unordered=false
 *      -XX:+JeandleDumpIR -XX:JeandleDumpDirectory=vector-off
 *      compiler.jeandle.TestAutoVectorization vector-off
 */

package compiler.jeandle;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestAutoVectorization {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static volatile int shared;

    static void kernelMap(int[] a, int x) {
        for (int i = 0; i < a.length; i++) {
            a[i] = (a[i] + x) * 3;
        }
    }

    static int kernelSum(int[] a) {
        int s = 0;
        for (int v : a) {
            s += v;
        }
        return s;
    }

    static void kernelStraight(int[] a, int x) {
        if (a.length >= 4) {
            a[0] = (a[0] + x) * 3;
            a[1] = (a[1] + x) * 3;
            a[2] = (a[2] + x) * 3;
            a[3] = (a[3] + x) * 3;
        }
    }

    static void kernelVolatile(int[] a) {
        for (int i = 0; i < a.length; i++) {
            a[i] = shared;
        }
    }

    static int kernelReferences(Object[] a) {
        int count = 0;
        for (Object v : a) {
            if (v != null) {
                count++;
            }
        }
        return count;
    }

    private static void exercise(int n, int x) {
        int[] a = new int[n];
        Object[] refs = new Object[n];
        int sum = 0;
        for (int i = 0; i < n; i++) {
            a[i] = i * 0x9e3779b9;
            sum += (a[i] + x) * 3;
            if ((i & 1) != 0) {
                refs[i] = a;
            }
        }
        Asserts.assertEquals(kernelReferences(refs), n / 2);
        kernelMap(a, x);
        Asserts.assertEquals(kernelSum(a), sum);
        kernelStraight(a, x);
        for (int i = 0; i < n; i++) {
            int expected = (i * 0x9e3779b9 + x) * 3;
            if (n >= 4 && i < 4) {
                expected = (expected + x) * 3;
            }
            Asserts.assertEquals(a[i], expected);
        }
        shared = x;
        kernelVolatile(a);
        for (int v : a) {
            Asserts.assertEquals(v, x);
        }
    }

    public static void main(String[] args) throws Exception {
        String dumps = args[0];
        Files.createDirectories(Path.of(dumps));
        boolean enabled = dumps.equals("vector-on");
        Method[] kernels = {
            TestAutoVectorization.class.getDeclaredMethod("kernelMap", int[].class, int.class),
            TestAutoVectorization.class.getDeclaredMethod("kernelSum", int[].class),
            TestAutoVectorization.class.getDeclaredMethod("kernelStraight", int[].class, int.class),
            TestAutoVectorization.class.getDeclaredMethod("kernelVolatile", int[].class),
            TestAutoVectorization.class.getDeclaredMethod("kernelReferences", Object[].class)
        };
        for (int i = 0; i < 500; i++) {
            exercise(i & 31, i);
        }
        for (Method m : kernels) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(m, 4), "enqueue " + m);
            Asserts.assertTrue(WB.isMethodCompiled(m), "ordinary entry " + m);
        }
        for (int n : new int[] {0, 1, 2, 3, 4, 15, 16, 17, 257, 4097}) {
            exercise(n, n * Integer.MAX_VALUE);
        }
        for (Method m : kernels) {
            Asserts.assertTrue(WB.isMethodCompiled(m), "after execution " + m);
            FileCheck ir = new FileCheck(dumps, m, true);
            ir.selectFunction("^define .*TestAutoVectorization_" + m.getName() + ".*\\.root");
            if (m.getName().equals("kernelVolatile")) {
                ir.checkPatternAnywhere("load atomic i32, .* seq_cst");
            } else if (m.getName().equals("kernelReferences")) {
                ir.checkPatternAnywhere("load atomic ptr addrspace\\([13]\\), .* unordered");
                ir.checkNotPattern("load <[0-9]+ x (ptr|i32|i64)");
            } else if (enabled) {
                ir.checkPatternAnywhere("load <[0-9]+ x i32>");
                if (m.getName().equals("kernelSum")) {
                    ir.checkPatternAnywhere("@llvm.vector.reduce.add.v[0-9]+i32");
                } else {
                    ir.checkPatternAnywhere("store <[0-9]+ x i32>");
                }
            } else {
                ir.checkNotPattern("(load|store) <[0-9]+ x i32>");
                ir.checkPatternAnywhere("load atomic i32, .* unordered");
            }
        }
    }
}
