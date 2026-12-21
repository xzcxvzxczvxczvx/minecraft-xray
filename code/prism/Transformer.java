package prism;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

// ASM transformer for the robust render-loop hook. Rewrites the HUD entry method of
// net.minecraft.client.gui.Gui to insert, at method entry:
//     prism.GlBridge.onHud(graphics);    // ALOAD 1 ; INVOKESTATIC
// so prism draws from INSIDE MC's HUD render pass.
//
// IDEMPOTENT: Lunar/mixin retransforms Gui repeatedly and JVMTI feeds the already
// transformed bytes back in, so we first scan for our existing call and skip if
// present (otherwise the call stacks on every retransform). Core ASM only (no tree).
public class Transformer {

    static final String HOOK_OWNER = "prism/GlBridge";
    static final String HOOK_NAME  = "onHud";
    static final String HOOK_DESC  = "(Ljava/lang/Object;)V";

    private static boolean isTarget(String mn, String desc) {
        String wantMethod = GlBridge.hookMethod, wantDesc = GlBridge.hookDesc;
        if (wantMethod == null) return false;
        if (!wantMethod.equals(mn)) return false;
        // exact descriptor when given (obf overloads); else the GuiGraphics-first prefix.
        return wantDesc != null ? wantDesc.equals(desc)
                : desc.startsWith("(Lnet/minecraft/client/gui/GuiGraphics");
    }

    public byte[] transform(String name, byte[] data) {
        String want = GlBridge.hookClass;
        if (want == null || !want.equals(name)) return null;
        try {
            ClassReader cr = new ClassReader(data);

            // pass 1: is our hook already present in the target method?
            final boolean[] hooked = { false };
            cr.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public MethodVisitor visitMethod(int a, String mn, String desc, String s, String[] e) {
                    if (!isTarget(mn, desc)) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitMethodInsn(int op, String owner, String nm, String d, boolean itf) {
                            if (HOOK_OWNER.equals(owner) && HOOK_NAME.equals(nm)) hooked[0] = true;
                        }
                    };
                }
            }, 0);
            if (hooked[0]) { log("transform Gui: already hooked, skip"); return null; }

            // pass 2: insert the hook at the target method's entry
            final boolean[] hit = { false };
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override public MethodVisitor visitMethod(int a, String mn, String desc, String s, String[] e) {
                    MethodVisitor mv = super.visitMethod(a, mn, desc, s, e);
                    if (!isTarget(mn, desc)) return mv;
                    hit[0] = true;
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitCode() {
                            super.visitCode();
                            visitVarInsn(Opcodes.ALOAD, 1);   // the graphics arg
                            visitMethodInsn(Opcodes.INVOKESTATIC, HOOK_OWNER, HOOK_NAME, HOOK_DESC, false);
                        }
                    };
                }
            }, 0);
            log("transform Gui: render hook " + (hit[0] ? "inserted" : "NOT FOUND"));
            return hit[0] ? cw.toByteArray() : null;
        } catch (Throwable t) {
            log("transform failed: " + t);
            return null;
        }
    }

    private static void log(String s) {
        try {
            Files.writeString(Path.of("C:\\Users\\user\\prism\\prism_payload.txt"),
                s + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignore) {}
    }
}
