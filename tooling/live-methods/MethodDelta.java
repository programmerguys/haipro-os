// SPDX-License-Identifier: Apache-2.0
// Offline build stage for a single class from an owned, frozen Android build.
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.*;
import com.android.tools.smali.dexlib2.immutable.*;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.StreamSupport;

/**
 * Assemble against the shipped schema, never the upstream Java field layout. Each operation
 * selects a single full descriptor. To remove A from A+B use A's predecessor as its donor.
 * Deliberately has no device connection, class loader, APK signing or installation code.
 */
public final class MethodDelta {
    private static final int STATIC = 8;
    private static final int PRIVATE = 2;
    private static final int UNSUPPORTED = 0x10000 | 0x1000 | 0x400 | 0x100 | 0x40;

    private static void check(boolean ok, String code) {
        if (!ok) throw new IllegalArgumentException(code);
    }

    private static String digest(byte[] code) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code));
    }

    private static ClassDef decode(byte[] bytes, String owner) {
        check(bytes.length >= 112 && bytes.length <= 16 * 1024 * 1024, "BAD_SIZE");
        check(new String(bytes, 0, 8, java.nio.charset.StandardCharsets.US_ASCII)
                .equals("dex\n039\0"), "UNSUPPORTED_DEX");
        var defs = new DexBackedDexFile(null, bytes).getClasses();
        check(defs.size() == 1, "REQUIRE_SINGLE_CLASS");
        ClassDef def = defs.iterator().next();
        check(owner.equals(def.getType()), "CLASS_MISMATCH");
        return ImmutableClassDef.of(def);
    }

    private static String symbol(MethodReference method) {
        return method.getName() + "(" + String.join("", method.getParameterTypes()) + ")" + method.getReturnType();
    }

    private static String field(FieldReference f) {
        return f.getName() + ":" + f.getType();
    }

    private static Method resolve(ClassDef def, String name) {
        var candidates = StreamSupport.stream(def.getMethods().spliterator(), false)
                .filter(m -> symbol(m).equals(name)).toList();
        check(candidates.size() == 1, "PROTOTYPE_MISMATCH");
        var method = candidates.get(0);
        check(!method.getName().startsWith("<") && (method.getAccessFlags() & UNSUPPORTED) == 0
                && method.getImplementation() != null, "EXCLUDED_METHOD");
        return method;
    }

    // Check all self-references against actual DEX members, including visibility widened by R8.
    private static void validate(ClassDef def, Method replacement) {
        var methods = new HashMap<String, Integer>();
        var fields = new HashMap<String, Integer>();
        for (Method m : def.getMethods()) methods.put(symbol(m), m.getAccessFlags());
        for (var f : def.getFields()) fields.put(field(f), f.getAccessFlags());
        for (var insn : replacement.getImplementation().getInstructions()) {
            if (!(insn instanceof ReferenceInstruction r)) continue;
            var ref = r.getReference();
            var opcode = insn.getOpcode().name;
            check(!(ref instanceof CallSiteReference || ref instanceof MethodHandleReference),
                    "UNSUPPORTED_DYNAMIC_CALL");
            if (ref instanceof MethodReference m && m.getDefiningClass().equals(def.getType())) {
                Integer flags = methods.get(symbol(m));
                check(flags != null, "UNRESOLVED_MEMBER");
                String family = (flags & STATIC) != 0 ? "invoke-static"
                        : ((flags & PRIVATE) != 0 || m.getName().equals("<init>")) ? "invoke-direct"
                        : "invoke-virtual";
                check(opcode.equals(family) || opcode.equals(family + "/range"), "CALL_KIND_MISMATCH");
            }
            if (ref instanceof FieldReference f && f.getDefiningClass().equals(def.getType())) {
                Integer flags = fields.get(field(f));
                check(flags != null, "UNRESOLVED_FIELD");
                check(opcode.startsWith((flags & STATIC) != 0 ? "s" : "i"), "FIELD_KIND_MISMATCH");
            }
        }
    }

    private static byte[] encode(ClassDef def) throws Exception {
        var pool = new DexPool(Opcodes.forDexVersion(39));
        pool.internClass(def);
        var out = new MemoryDataStore();
        try {
            pool.writeTo(out);
            return out.getData();
        } finally {
            out.close();
        }
    }

    private static ClassDef replace(ClassDef def, Method replacement) {
        var methods = new ArrayList<Method>();
        for (Method m : def.getMethods()) {
            if (symbol(m).equals(symbol(replacement))) {
                methods.add(new ImmutableMethod(m.getDefiningClass(), m.getName(), m.getParameters(),
                        m.getReturnType(), m.getAccessFlags(), m.getAnnotations(),
                        m.getHiddenApiRestrictions(), replacement.getImplementation()));
            } else methods.add(m);
        }
        return new ImmutableClassDef(def.getType(), def.getAccessFlags(), def.getSuperclass(),
                def.getInterfaces(), def.getSourceFile(), def.getAnnotations(), def.getFields(), methods);
    }

    public static void main(String[] args) throws Exception {
        check(args.length == 6, "Usage: CURRENT.dex SHA256 OWNER METHOD_WITH_DESCRIPTOR DONOR.dex OUT.dex");
        byte[] input = Files.readAllBytes(Path.of(args[0]));
        check(digest(input).equals(args[1]), "STALE_BASE");
        String owner = args[2];
        String symbol = args[3];
        ClassDef base = decode(input, owner);
        ClassDef donor = decode(Files.readAllBytes(Path.of(args[4])), owner);
        Method original = resolve(base, symbol), proposed = resolve(donor, symbol);
        check(((original.getAccessFlags() ^ proposed.getAccessFlags()) & STATIC) == 0, "STATIC_MISMATCH");
        validate(base, proposed);
        byte[] next = encode(replace(base, proposed));
        ClassDef roundtrip = decode(next, owner);
        byte[] canonical = encode(base);
        check(Arrays.equals(canonical, encode(replace(roundtrip, original))), "NON_TARGET_CHANGED");
        check(!Arrays.equals(canonical, next), "NO_CHANGE");
        Files.write(Path.of(args[5]), next, StandardOpenOption.CREATE_NEW);
        System.out.println(owner + "->" + symbol + " " + args[1] + " -> " + digest(next));
    }
}
