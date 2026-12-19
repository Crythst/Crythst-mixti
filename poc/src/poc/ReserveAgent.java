package poc;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Premain agent that adds a load-time reserved reference field $mixti_ext to the target class. */
public final class ReserveAgent {
    private ReserveAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        final String target = System.getProperty("poc.reserve.target", "poc.shapes.ReserveTarget");
        System.getProperties().put("poc.instrumentation", instrumentation);
        System.out.println("RESERVE_AGENT premain target=" + target);
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(Module module, ClassLoader loader, String className,
                                    Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                    byte[] classfileBuffer) {
                if (!target.equals(className.replace('/', '.'))) {
                    return null;
                }
                ClassReader reader = new ClassReader(classfileBuffer);
                ClassWriter writer = new ClassWriter(reader, 0);
                ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public void visitEnd() {
                        FieldVisitor fv = cv.visitField(Opcodes.ACC_PUBLIC,
                                "$mixti_ext", "Ljava/lang/Object;", null, null);
                        if (fv != null) {
                            fv.visitEnd();
                        }
                        super.visitEnd();
                    }
                };
                reader.accept(visitor, 0);
                System.out.println("RESERVE_AGENT transformed=" + target + " loader=" + loader);
                return writer.toByteArray();
            }
        }, false);
    }
}
