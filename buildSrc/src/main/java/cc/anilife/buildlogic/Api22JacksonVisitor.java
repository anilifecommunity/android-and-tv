package cc.anilife.buildlogic;

import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Backport reflection calls so the maintained Jackson security fixes remain usable on API22. */
public final class Api22JacksonVisitor {
    private Api22JacksonVisitor() {}

    public static ClassVisitor visitor(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor nextMethod = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (nextMethod == null) return null;
                return new MethodVisitor(Opcodes.ASM9, nextMethod) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method, String descriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKEVIRTUAL && method.equals("getParameterCount") && descriptor.equals("()I")
                                && (owner.equals("java/lang/reflect/Method") || owner.equals("java/lang/reflect/Constructor"))) {
                            // Both operations return the same count; getParameterTypes exists since API1.
                            super.visitMethodInsn(opcode, owner, "getParameterTypes", "()[Ljava/lang/Class;", false);
                            super.visitInsn(Opcodes.ARRAYLENGTH);
                        } else {
                            super.visitMethodInsn(opcode, owner, method, descriptor, isInterface);
                        }
                    }
                };
            }
        };
    }
}
