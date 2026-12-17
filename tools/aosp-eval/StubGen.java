import org.objectweb.asm.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public class StubGen {
    public static void main(String[] args) throws Exception {
        String outDir = args[0];
        String internalName = args[1];
        String superName = args[2];
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, superName, null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        Set<String> seen = new HashSet<>();
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String line; int count = 0;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] p = line.split("\\s+");
            String name = p[0], desc = p[1];
            if (name.equals("<init>") || name.equals("<clinit>")) continue;
            if (!seen.add(name + desc)) continue;
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null);
            mv.visitCode();
            Type ret = Type.getReturnType(desc);
            switch (ret.getSort()) {
                case Type.VOID: mv.visitInsn(Opcodes.RETURN); break;
                case Type.BOOLEAN: case Type.BYTE: case Type.CHAR: case Type.SHORT: case Type.INT:
                    mv.visitInsn(Opcodes.ICONST_0); mv.visitInsn(Opcodes.IRETURN); break;
                case Type.LONG: mv.visitInsn(Opcodes.LCONST_0); mv.visitInsn(Opcodes.LRETURN); break;
                case Type.FLOAT: mv.visitInsn(Opcodes.FCONST_0); mv.visitInsn(Opcodes.FRETURN); break;
                case Type.DOUBLE: mv.visitInsn(Opcodes.DCONST_0); mv.visitInsn(Opcodes.DRETURN); break;
                default: mv.visitInsn(Opcodes.ACONST_NULL); mv.visitInsn(Opcodes.ARETURN); break;
            }
            mv.visitMaxs(2, 2);
            mv.visitEnd();
            count++;
        }
        MethodVisitor load = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "loadLibrary", "(Ljava/lang/String;)V", null, null);
        load.visitCode();
        load.visitVarInsn(Opcodes.ALOAD, 0);
        load.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "load", "(Ljava/lang/String;)V", false);
        load.visitInsn(Opcodes.RETURN);
        load.visitMaxs(1, 1);
        load.visitEnd();
        MethodVisitor setB = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeSetHealthBinder", "(Landroid/os/IBinder;)V", null, null);
        setB.visitEnd();
        MethodVisitor setA = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeSetApexBinder", "(Landroid/os/IBinder;)V", null, null);
        setA.visitEnd();
        MethodVisitor setV = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeSetVoldBinder", "(Landroid/os/IBinder;)V", null, null);
        setV.visitEnd();
        MethodVisitor inst = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeInstallHooks", "()V", null, null);
        inst.visitEnd();
        MethodVisitor instSp = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeInstallSystemPropertiesHook", "()V", null, null);
        instSp.visitEnd();
        MethodVisitor instSs = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeInstallSystemServerHooks", "()V", null, null);
        instSs.visitEnd();
        MethodVisitor instPm = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeInstallPowerManagerHooks", "()V", null, null);
        instPm.visitEnd();
        MethodVisitor instBs = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeInstallBatteryStatsHooks", "()V", null, null);
        instBs.visitEnd();
        MethodVisitor instBinder = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE, "nativeInstallBinderHooks", "()V", null, null);
        instBinder.visitEnd();
        cw.visitEnd();
        Path out = Paths.get(outDir, internalName + ".class");
        Files.createDirectories(out.getParent());
        Files.write(out, cw.toByteArray());
        System.out.println("StubGen: wrote " + out + " methods=" + count);
    }
}
