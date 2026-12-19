// Android 13, flattened com.android.tethering APEX. Rootless Android may
// fail to open any subset of the kernel accounting maps. Skip only absent
// maps, preserving all other deletions, catch blocks and userspace cleanup.
import java.io.File;
import java.util.List;
import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.builder.MutableMethodImplementation;
import org.jf.dexlib2.builder.instruction.BuilderInstruction21t;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.instruction.formats.Instruction22c;
import org.jf.dexlib2.iface.reference.FieldReference;
import org.jf.dexlib2.immutable.ImmutableMethod;
import org.jf.dexlib2.rewriter.DexRewriter;
import org.jf.dexlib2.rewriter.Rewriter;
import org.jf.dexlib2.rewriter.RewriterModule;
import org.jf.dexlib2.rewriter.Rewriters;
import org.jf.dexlib2.writer.io.FileDataStore;
import org.jf.dexlib2.writer.pool.DexPool;

public class NetworkStatsCompat extends RewriterModule {
    private static final String SERVICE = "Lcom/android/server/net/NetworkStatsService;";
    private static final List<String> MAPS = List.of("mCookieTagMap", "mStatsMapA",
            "mStatsMapB", "mUidCounterSetMap", "mAppUidStatsMap");
    private boolean patched;

    @Override public Rewriter<Method> getMethodRewriter(Rewriters rewriters) {
        return method -> {
            if (!method.getDefiningClass().equals(SERVICE)
                    || !method.getName().equals("deleteKernelTagData")
                    || !method.getParameterTypes().equals(List.of("I"))
                    || !method.getReturnType().equals("V")) return method;
            var code = new MutableMethodImplementation(method.getImplementation());
            var instructions = code.getInstructions();
            int next = instructions.size() - 1;
            if (instructions.get(next).getOpcode() != Opcode.RETURN_VOID)
                throw new IllegalStateException("Unexpected method exit");
            int remaining = MAPS.size();
            for (int i = next - 1; i >= 0; --i) {
                if (instructions.get(i).getOpcode() != Opcode.IGET_OBJECT) continue;
                var get = (Instruction22c) instructions.get(i);
                var field = (FieldReference) get.getReference();
                if (!field.getDefiningClass().equals(SERVICE)
                        || !field.getType().endsWith("/IBpfMap;")
                        || !field.getName().equals(MAPS.get(--remaining)))
                    throw new IllegalStateException("Unexpected field " + field);
                // Each block reads one map. If null, continue at the next
                // field read (or return). dexlib relocates all try ranges.
                code.addInstruction(i + 1, new BuilderInstruction21t(
                        Opcode.IF_EQZ, get.getRegisterA(), code.newLabelForIndex(next)));
                next = i;
            }
            if (remaining != 0 || next != 0)
                throw new IllegalStateException("Unexpected map layout");
            patched = true;
            return new ImmutableMethod(SERVICE, method.getName(), method.getParameters(),
                    method.getReturnType(), method.getAccessFlags(), method.getAnnotations(),
                    method.getHiddenApiRestrictions(), code);
        };
    }

    public static void main(String[] args) throws Exception {
        var opcodes = Opcodes.forDexVersion(39);
        var input = DexFileFactory.loadDexFile(args[0], opcodes);
        var pool = new DexPool(opcodes);
        var module = new NetworkStatsCompat();
        var rewriter = new DexRewriter(module).getClassDefRewriter();
        for (var cls : input.getClasses())
            pool.internClass(cls.getType().equals(SERVICE) ? rewriter.rewrite(cls) : cls);
        if (!module.patched) throw new IllegalStateException("Missing NetworkStats method");
        var out = new FileDataStore(new File(args[1]));
        try {
            pool.writeTo(out);
        } finally {
            out.close();
        }
    }
}
