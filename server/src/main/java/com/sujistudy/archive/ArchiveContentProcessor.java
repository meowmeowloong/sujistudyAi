package com.sujistudy.archive;

import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class ArchiveContentProcessor {

    private static final Pattern IMG = Pattern.compile("!\\[([^\\]]*)\\]\\(([^)\\s]+)(?:\\s+\"[^\"]*\")?\\)");
    private static final Pattern NOISE_FILENAME = Pattern.compile(
            ".*(logo|pay|weixin|wechat|zhifubao|alipay|qrcode|erweima|close|icon|avatar|default|spacer|loading"
                    + "|share|reward|advert|guanggao|qgwc|quoteclose|recharge|payhelp).*",
            Pattern.CASE_INSENSITIVE);

    public ProcessedContent process(long materialId, String markdown, Map<String, byte[]> referencedAssets) {
        List<KeptImage> kept = new ArrayList<>();
        List<DroppedImage> dropped = new ArrayList<>();
        Set<String> usedNames = new HashSet<>();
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
            if (NOISE_FILENAME.matcher(filename).matches()) {
                dropped.add(new DroppedImage(ref, filename, "filename"));
                continue;
            }
            if (bytes.length < 3000) {
                dropped.add(new DroppedImage(ref, filename, "too-small"));
                continue;
            }

            BufferedImage image = readImage(bytes);
            if (image != null && (image.getWidth() < 60 || image.getHeight() < 60)) {
                dropped.add(new DroppedImage(ref, filename, "too-small"));
                continue;
            }

            String objectKey = "materials/" + materialId + "/assets/" + uniqueName(filename, usedNames);
            Integer width = image == null ? null : image.getWidth();
            Integer height = image == null ? null : image.getHeight();
            kept.add(new KeptImage(ref, objectKey, filename, width, height, bytes.length));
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
