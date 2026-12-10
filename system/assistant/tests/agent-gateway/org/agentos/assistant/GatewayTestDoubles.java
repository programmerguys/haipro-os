package org.agentos.assistant;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

final class TaskRequests {
    static volatile java.util.function.BiConsumer<File,String> beforeWrite;
    static org.json.JSONObject publishedOptions;
    /** The `foreground` the last published task.json was written with. */
    static String publishedForeground;
    static org.json.JSONObject control(String method, org.json.JSONObject params) { throw new AssertionError(method); }
    static String submit(String prompt, String foreground, android.graphics.Bitmap image, String thread,
                         org.json.JSONObject options, BeforePublish before) throws Exception {
        before.persist("123");
        publishedOptions = options;
        publishedForeground = foreground;
        return "123";
    }
    interface BeforePublish { void persist(String taskId) throws Exception; }
    static void write(File file, String value) throws java.io.IOException {
        java.util.function.BiConsumer<File,String> observer=beforeWrite;
        if(observer!=null)observer.accept(file,value);
        File temporary = new File(file.getPath() + ".tmp");
        Files.write(temporary.toPath(), value.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
final class TaskRuntime {
    static final File ROOT = tasks();
    static final File TASKS = new File(ROOT, "tasks");
    static { TASKS.mkdirs(); }
    private static File tasks(){try{return Files.createTempDirectory("taku-gateway-host-tasks-").toFile();}catch(java.io.IOException failure){throw new ExceptionInInitializerError(failure);}}
}
