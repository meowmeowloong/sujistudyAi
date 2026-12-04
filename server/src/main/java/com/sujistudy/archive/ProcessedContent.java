package com.sujistudy.archive;

import java.util.List;

public record ProcessedContent(String rewrittenMarkdown, List<KeptImage> keptImages,
                               List<DroppedImage> droppedImages) {
}
