// SPDX-License-Identifier: Apache-2.0
import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;
import javax.lang.model.element.*;
import javax.lang.model.type.TypeKind;
import javax.lang.model.util.Elements;
import javax.tools.*;

/**
 * A build-time front end. It only considers files explicitly pinned by the owning build.
 * No method names are specified in that manifest. javac resolves overloads and field owners.
 */
public final class Weave {
    private static final Set<TypeKind> SCALAR = Set.of(TypeKind.INT, TypeKind.FLOAT, TypeKind.DOUBLE);
    private static final Set<String> MATH = Set.of("abs","max","min","hypot","exp","log","sqrt","pow",
            "acos","asin","atan","atan2","tan","sin","cos","floor","ceil","signum","round","copySign");
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static void require(boolean condition, String code) {
        if (!condition) throw new IllegalArgumentException(code);
    }
    private static String code(TypeKind k) {
        return switch(k) {case INT -> "I"; case FLOAT -> "F"; case DOUBLE -> "D"; default -> "?";};
    }
    private static String key(Elements elements, ExecutableElement m) {
        String owner = elements.getBinaryName((TypeElement)m.getEnclosingElement()).toString();
        return owner + "#" + m.getSimpleName() + "(" + m.getParameters().stream()
            .map(a -> code(a.asType().getKind())).collect(Collectors.joining()) + ")" + code(m.getReturnType().getKind());
    }

    private static final class Candidate {
        final ExecutableElement method;
        final MethodTree tree;
        final CompilationUnitTree file;
        final Map<String,String> values = new LinkedHashMap<>();
        final Set<ExecutableElement> calls = new HashSet<>();
        String reason;
        Candidate(ExecutableElement method, MethodTree tree, CompilationUnitTree file) {
            this.method = method;
            this.tree = tree;
            this.file = file;
        }
        void scan(Trees trees, TreePath path) {
            var flags = method.getModifiers();
            if (method.getKind() != ElementKind.METHOD || tree.getBody() == null
                    || flags.contains(Modifier.NATIVE) || flags.contains(Modifier.SYNCHRONIZED)) {
                reason = "not-ordinary"; return;
            }
            if (!SCALAR.contains(method.getReturnType().getKind())
                    || method.getParameters().stream().anyMatch(a -> !SCALAR.contains(a.asType().getKind()))) {
                reason = "signature"; return;
            }
            var statements = tree.getBody().getStatements();
            if (statements.size()!=1 || !(statements.get(0) instanceof ReturnTree value)) {
                reason = "non-expression"; return;
            }
            for (var p : method.getParameters()) values.put(p.getSimpleName().toString(), p.getSimpleName().toString());
            TreePath result = TreePath.getPath(path, value.getExpression());
            if (!allowed(trees,result)) reason="unsupported-effects";
            if (values.size()>32 || values.containsKey("__liveMethod")) reason="invalid-locals";
        }
        boolean allowed(Trees trees, TreePath path) {
            if (path == null) return false;
            Tree tree = path.getLeaf();
            if (tree instanceof LiteralTree literal) return literal.getValue() instanceof Number;
            if (tree instanceof IdentifierTree || tree instanceof MemberSelectTree) {
                Element element = trees.getElement(path);
                if (!(element instanceof VariableElement v) || !SCALAR.contains(v.asType().getKind())) return false;
                if (v.getKind() == ElementKind.PARAMETER) return method.getParameters().contains(v);
                if (v.getKind() != ElementKind.FIELD || !v.getModifiers().contains(Modifier.FINAL)
                        || !method.getEnclosingElement().equals(v.getEnclosingElement())) return false;
                if (tree instanceof MemberSelectTree select && !select.getExpression().toString().equals("this")) return false;
                String name=v.getSimpleName().toString();
                if (method.getParameters().stream().anyMatch(a -> a.getSimpleName().contentEquals(name))) return false;
                String access=v.getModifiers().contains(Modifier.STATIC)?name:"this."+name;
                String old=values.putIfAbsent(name,access);
                return old==null||old.equals(access);
            }
            if (tree instanceof ParenthesizedTree t) return allowed(trees,new TreePath(path,t.getExpression()));
            if (tree instanceof TypeCastTree t) return SCALAR.contains(trees.getTypeMirror(path).getKind())
                    && allowed(trees,new TreePath(path,t.getExpression()));
            if (tree instanceof UnaryTree t) return (tree.getKind()==Tree.Kind.UNARY_MINUS||tree.getKind()==Tree.Kind.UNARY_PLUS)
                    && allowed(trees,new TreePath(path,t.getExpression()));
            if (tree instanceof BinaryTree t) return allowed(trees,new TreePath(path,t.getLeftOperand()))
                    && allowed(trees,new TreePath(path,t.getRightOperand()));
            if (tree instanceof ConditionalExpressionTree t) return allowed(trees,new TreePath(path,t.getCondition()))
                    && allowed(trees,new TreePath(path,t.getTrueExpression())) && allowed(trees,new TreePath(path,t.getFalseExpression()));
            if (tree instanceof MethodInvocationTree t) {
                if (!(trees.getElement(path) instanceof ExecutableElement callee)) return false;
                if (callee.getEnclosingElement().equals(method.getEnclosingElement())) {
                    var flags=callee.getModifiers();
                    if (!(flags.contains(Modifier.PRIVATE)||flags.contains(Modifier.STATIC)||flags.contains(Modifier.FINAL))) return false;
                    if (!(t.getMethodSelect() instanceof IdentifierTree)) return false;
                    calls.add(callee);
                } else {
                    if (!(callee.getEnclosingElement() instanceof TypeElement owner)
                            || !owner.getQualifiedName().contentEquals("java.lang.Math")
                            || !MATH.contains(callee.getSimpleName().toString())
                            || !callee.getModifiers().contains(Modifier.STATIC)) return false;
                    if (t.getMethodSelect() instanceof MemberSelectTree m &&
                            !(trees.getElement(new TreePath(new TreePath(path,m),m.getExpression())) instanceof TypeElement)) return false;
                }
                for (var arg:t.getArguments()) if (!allowed(trees,new TreePath(path,arg))) return false;
                return true;
            }
            return false;
        }
        String prefix(String id) {
            String conversion = switch(method.getReturnType().getKind()){
                case INT -> "asInt";case FLOAT -> "asFloat";case DOUBLE -> "asDouble";default -> throw new AssertionError();
            };
            return "\n        org.agentos.live.MethodRuntime.Body __liveMethod = org.agentos.live.MethodRuntime.lookup(\""
                + id + "\");\n        if (__liveMethod != null) return __liveMethod." + conversion
                + "(new double[]{" + String.join(",", values.values()) + "});\n";
        }
    }

    public static void main(String[] args) throws Exception {
        require(args.length==4,"Usage: Weave SOURCE_ROOT SHA256_LIST COMPILE_CP NEW_DIRECTORY");
        Path root=Path.of(args[0]).toRealPath(),out=Path.of(args[3]);
        var paths=new LinkedHashSet<Path>();
        for (String line:Files.readAllLines(Path.of(args[1]))) {
            var parts=line.split("  ",2);
            require(parts.length==2 && parts[1].endsWith(".java"),"invalid-source-record");
            Path source=root.resolve(parts[1]).toRealPath();
            require(source.startsWith(root) && paths.add(source) && hash(Files.readAllBytes(source)).equals(parts[0]),"source-mismatch");
        }
        require(!paths.isEmpty()&&!Files.exists(out),"empty-or-existing-output");
        JavaCompiler compiler=ToolProvider.getSystemJavaCompiler();
        try (var fm=compiler.getStandardFileManager(null,Locale.ROOT,StandardCharsets.UTF_8)) {
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            var task=(JavacTask)compiler.getTask(null,fm,diagnostics,List.of("-proc:none","--release","11","-classpath",args[2]),
                    null,fm.getJavaFileObjectsFromPaths(paths));
            var files=new ArrayList<CompilationUnitTree>();
            task.parse().forEach(files::add);task.analyze();
            for (var diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) throw new IllegalArgumentException("javac-errors: " + diagnostic);
            }
            var trees=Trees.instance(task);
            var found=new LinkedHashMap<ExecutableElement,Candidate>();
            for(var file:files) new TreePathScanner<Void,Void>(){
                public Void visitMethod(MethodTree tree,Void unused) {
                    if (trees.getElement(getCurrentPath()) instanceof ExecutableElement method) {
                        var c=new Candidate(method,tree,file);
                        c.scan(trees,getCurrentPath());found.put(method,c);
                    }
                    return null;
                }
            }.scan(file,null);
            var approved=new LinkedHashSet<ExecutableElement>();
            boolean changed;
            do {
                changed=false;
                for (var c:found.values()) if(c.reason==null && approved.containsAll(c.calls)) changed|=approved.add(c.method);
            }while(changed);
            Files.createDirectory(out);
            var manifest=new StringBuilder("id\tresult\tsymbols\tpublic\n");
            var excluded=new StringBuilder("method\treason\n");
            var ids=new HashSet<String>();
            for (var file:files) {
                Path src=Path.of(file.getSourceFile().toUri()).toRealPath();
                StringBuilder result=new StringBuilder(Files.readString(src));
                var insertions=new TreeMap<Integer,String>(Comparator.reverseOrder());
                for (var c:found.values()) if(c.file==file){
                    if (!approved.contains(c.method)) {
                        excluded.append(c.method.getEnclosingElement()).append('#').append(c.method).append('\t')
                          .append(c.reason==null?"unresolved-dependency":c.reason).append('\n');continue;
                    }
                    String id=key(task.getElements(),c.method);
                    require(ids.add(id),"duplicate-id");
                    int start=(int)trees.getSourcePositions().getStartPosition(file,c.tree.getBody());
                    require(start>=0&&result.charAt(start)=='{',"bad-position");
                    insertions.put(start+1,c.prefix(id));
                    manifest.append(id).append('\t').append(code(c.method.getReturnType().getKind())).append('\t')
                       .append(String.join(",",c.values.keySet())).append('\t')
                       .append(c.method.getModifiers().contains(Modifier.PUBLIC)).append('\n');
                }
                insertions.forEach((i,s)->result.insert(i.intValue(),s));
                Path target=out.resolve(root.relativize(src));Files.createDirectories(target.getParent());Files.writeString(target,result);
            }
            Files.writeString(out.resolve("methods.tsv"),manifest.toString());
            Files.writeString(out.resolve("excluded.tsv"),excluded.toString());
        }
    }
}
