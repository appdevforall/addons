package dev.omar.plugin.iconsrepo.data.importer;

import android.os.Build;

import org.xmlpull.v1.XmlPullParserFactory;
import org.xmlpull.v1.XmlSerializer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SvgToVectorImporter implements IconImporter {

    private static final Pattern PATH_D_PATTERN =
            Pattern.compile("<path[^>]*\\sd\\s*=\\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);

    private static final String VECTOR_NAMESPACE = "http://schemas.android.com/apk/res/android";
    private static final String DEFAULT_WIDTH = "24dp";
    private static final String DEFAULT_HEIGHT = "24dp";
    private static final String DEFAULT_VIEWPORT_WIDTH = "24";
    private static final String DEFAULT_VIEWPORT_HEIGHT = "24";
    private static final String DEFAULT_FILL_COLOR = "#FF000000";

    @Override
    public ImportIconResult importIcon(ImportParams params) {
        try {
            String pathData = extractPathData(params.source.getStream());
            if (pathData == null || pathData.isEmpty()) {
                return ImportIconResult.error("No path data found in SVG");
            }

            String rawXml = buildVectorXml(params, pathData);
            String resourceName = sanitizeFileName(params.source.getName());
            String fileName = resourceName + ".xml";

            List<File> destDirs = params.dest.getDrawableDirectories(params.currentProject);
            if (destDirs.isEmpty()) {
                return ImportIconResult.error("No target drawable directory found");
            }

            // Never replace a drawable the project already has: a module that has one with this
            // name is skipped, and the user is told which.
            List<String> skipped = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            int importedCount = 0;
            for (File destDir : destDirs) {
                File outputFile = new File(destDir, fileName);
                File existing = findResource(destDir, resourceName);
                if (existing != null) {
                    skipped.add(displayPath(params, existing));
                    continue;
                }
                // One failing module must not hide the ones already written.
                try {
                    writeAtomically(outputFile, rawXml.getBytes(StandardCharsets.UTF_8));
                    importedCount++;
                } catch (IOException e) {
                    failed.add(displayPath(params, outputFile) + " (" + e.getMessage() + ")");
                }
            }

            StringBuilder report = new StringBuilder();
            if (!skipped.isEmpty()) {
                report.append("Skipped, already exists: ").append(String.join(", ", skipped));
            }
            if (!failed.isEmpty()) {
                if (report.length() > 0) report.append(". ");
                report.append("Failed: ").append(String.join(", ", failed));
            }

            if (importedCount == 0) {
                return ImportIconResult.error("Nothing imported. " + report);
            }
            if (report.length() > 0) {
                return ImportIconResult.success("Imported " + importedCount + ". " + report);
            }

            return ImportIconResult.success();
        } catch (Exception e) {
            return ImportIconResult.error(e.getMessage());
        }
    }

    /**
     * Files.write can leave a partial file behind, which findResource would then treat as an
     * existing drawable and skip on every retry. Write a hidden staging file (aapt ignores
     * dot-files) and move it into place only once it is complete.
     */
    private void writeAtomically(File outputFile, byte[] content) throws IOException {
        Path target = outputFile.toPath();
        Path dir = Objects.requireNonNull(target.getParent());
        Files.createDirectories(dir);
        Path staging = dir.resolve("." + outputFile.getName() + ".tmp");
        try {
            Files.write(staging, content);
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, target);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private String extractPathData(InputStream svgStream) throws IOException {
        try (svgStream) {
            String content;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                content = new String(svgStream.readAllBytes(), StandardCharsets.UTF_8);
            } else {
                content = new String(readAllBytes(svgStream), StandardCharsets.UTF_8);
            }
            Matcher matcher = PATH_D_PATTERN.matcher(content);
            return matcher.find() ? matcher.group(1) : null;
        }
    }

    private byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int len;
        byte[] buff = new byte[1024];
        while ((len = in.read(buff)) != -1) {
            out.write(buff, 0, len);
        }
        out.flush();
        out.close();
        return out.toByteArray();
    }

    private String buildVectorXml(ImportParams params, String pathData) throws Exception {
        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XmlSerializer serializer = factory.newSerializer();

        StringWriter writer = new StringWriter();
        serializer.setOutput(writer);
        serializer.setFeature("http://xmlpull.org/v1/doc/features.html#indent-output", true);
        serializer.startDocument("UTF-8", true);
        serializer.startTag(null, "vector");
        serializer.attribute(null, "xmlns:android", VECTOR_NAMESPACE);
        serializer.attribute(null, "android:width", DEFAULT_WIDTH);
        serializer.attribute(null, "android:height", DEFAULT_HEIGHT);
        serializer.attribute(null, "android:viewportWidth", DEFAULT_VIEWPORT_WIDTH);
        serializer.attribute(null, "android:viewportHeight", DEFAULT_VIEWPORT_HEIGHT);

        if (params.isUsedTint()) {
            serializer.attribute(null, "android:tint", params.tint);
        }

        serializer.startTag(null, "path");
        serializer.attribute(null, "android:fillColor", DEFAULT_FILL_COLOR);
        serializer.attribute(null, "android:pathData", pathData);
        serializer.endTag(null, "path");

        serializer.endTag(null, "vector");
        serializer.endDocument();
        serializer.flush();

        return writer.toString();
    }

    /**
     * A drawable with this resource name in any format (ic_home.png, ic_home.9.png, ic_home.xml),
     * since Android resource names exclude the extension and two would collide.
     */
    private File findResource(File dir, String resourceName) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            String n = f.getName();
            int dot = n.indexOf('.');
            if ((dot < 0 ? n : n.substring(0, dot)).equals(resourceName)) {
                return f;
            }
        }
        return null;
    }

    private String displayPath(ImportParams params, File file) {
        File root = params.currentProject != null ? params.currentProject.getRootDir() : null;
        if (root != null) {
            try {
                return root.toPath().relativize(file.toPath()).toString();
            } catch (IllegalArgumentException ignored) {
                // Not under the project root; fall through to the absolute path.
            }
        }
        return file.getPath();
    }

    private String sanitizeFileName(String name) {
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
