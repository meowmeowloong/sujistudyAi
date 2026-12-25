package com.sujistudy.archive;

import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class ArchiveContentProcessor {

    private static final Pattern IMG = Pattern.compile("!\\[([^\\]]*)\\]\\(([^)\\s]+)(?:\\s+\"[^\"]*\")?\\)");

    public ProcessedContent process(long materialId, String markdown, Map<String, byte[]> referencedAssets) {
        List<KeptImage> kept = new ArrayList<>();
        List<DroppedImage> dropped = new ArrayList<>();
        Set<String> usedNames = new HashSet<>();
        Map<String, String> objectKeysByHash = new HashMap<>();
        Map<String, KeptImage> imagesByHash = new HashMap<>();
        String rewrittenMarkdown = markdown;
        Matcher matcher = IMG.matcher(markdown);
        while (matcher.find()) {
            String ref = matcher.group(2);
            if (ref.startsWith("http://") || ref.startsWith("https://")) {
                continue;
            }

            String filename = ref.substring(Math.max(ref.lastIndexOf('/'), ref.lastIndexOf('\\')) + 1);
            byte[] bytes = referencedAssets.get(ref);
            if (bytes == null) {
                dropped.add(new DroppedImage(ref, filename, "missing"));
                continue;
            }

            String hash = sha256(bytes);
            String objectKey = objectKeysByHash.get(hash);
            if (objectKey == null) {
                objectKey = "materials/" + materialId + "/assets/" + uniqueName(filename, usedNames);
                objectKeysByHash.put(hash, objectKey);
                BufferedImage image = readImage(bytes);
                Integer width = image == null ? null : image.getWidth();
                Integer height = image == null ? null : image.getHeight();
                KeptImage keptImage = new KeptImage(ref, objectKey, filename, width, height, bytes.length);
                imagesByHash.put(hash, keptImage);
                kept.add(keptImage);
            } else {
                KeptImage keptImage = imagesByHash.get(hash);
                List<String> aliases = new ArrayList<>(keptImage.aliases());
                if (!aliases.contains(ref)) {
                    aliases.add(ref);
                }
                KeptImage updated = new KeptImage(keptImage.originalRef(), keptImage.objectKey(), keptImage.filename(),
                        keptImage.width(), keptImage.height(), keptImage.sizeBytes(), List.copyOf(aliases));
                kept.set(kept.indexOf(keptImage), updated);
                imagesByHash.put(hash, updated);
            }
            rewrittenMarkdown = rewrittenMarkdown.replace("(" + ref + ")", "(" + objectKey + ")");
        }
        return new ProcessedContent(rewrittenMarkdown, kept, dropped);
    }

    private static BufferedImage readImage(byte[] bytes) {
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException exception) {
            return null;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前运行环境缺少 SHA-256 支持", exception);
        }
    }

    private static String uniqueName(String filename, Set<String> usedNames) {
        String safeName = filename.replaceAll("[^A-Za-z0-9._-]", "_");
        int extensionStart = safeName.lastIndexOf('.');
        if (extensionStart <= 0) {
            extensionStart = safeName.length();
        }
        String stem = safeName.substring(0, extensionStart);
        String extension = safeName.substring(extensionStart);
        String candidate = safeName;
        for (int suffix = 2; !usedNames.add(candidate); suffix++) {
            candidate = stem + "-" + suffix + extension;
        }
        return candidate;
    }
}
