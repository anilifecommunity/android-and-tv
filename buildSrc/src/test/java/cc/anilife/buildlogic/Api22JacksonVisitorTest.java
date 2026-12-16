package cc.anilife.buildlogic;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import static org.junit.Assert.*;

public class Api22JacksonVisitorTest {
    public static class Fixture {
        public static int method(Method method) { return method.getParameterCount(); }
        public static int constructor(Constructor<?> constructor) { return constructor.getParameterCount(); }
        public static String untouched(String value) { return value.trim(); }
    }

    @Test public void removesUnavailableCallsAndPreservesCountsAndOtherCode() throws Exception {
        String name = Fixture.class.getName();
        byte[] original;
        try (InputStream input = Fixture.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
            original = input.readAllBytes();
        }
        assertEquals(2, unavailableCalls(original));
        ClassWriter output = new ClassWriter(0);
        new ClassReader(original).accept(Api22JacksonVisitor.visitor(output), 0);
        byte[] transformed = output.toByteArray();
        assertEquals(0, unavailableCalls(transformed));
        Class<?> fixture = new ClassLoader(Fixture.class.getClassLoader()) {
            Class<?> define() { return defineClass(name, transformed, 0, transformed.length); }
        }.define();
        assertEquals(0, fixture.getMethod("method", Method.class).invoke(null, String.class.getMethod("length")));
        assertEquals(2, fixture.getMethod("method", Method.class).invoke(null, String.class.getMethod("substring", int.class, int.class)));
        assertEquals(0, fixture.getMethod("constructor", Constructor.class).invoke(null, String.class.getConstructor()));
        assertEquals(1, fixture.getMethod("constructor", Constructor.class).invoke(null, String.class.getConstructor(String.class)));
        assertEquals("kept", fixture.getMethod("untouched", String.class).invoke(null, " kept "));
    }

    private static int unavailableCalls(byte[] bytes) {
        AtomicInteger calls = new AtomicInteger();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method, String descriptor, boolean isInterface) {
                        if (owner.startsWith("java/lang/reflect/") && method.equals("getParameterCount")) calls.incrementAndGet();
                    }
                };
            }
        }, 0);
        return calls.get();
    }
}
