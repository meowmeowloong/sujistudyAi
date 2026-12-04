package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.extract.TextNormalizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class QuickRefBuilder {

    private static final int LIMIT = 400;
    private static final Pattern SENTENCE_BOUNDARY = Pattern.compile("(?<=[。！？；])");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern HEADING = Pattern.compile("^(?:第.+?[章节]|目录|题型)");
    private static final Pattern DOT_LEADER = Pattern.compile("\\.{121,}");
    private static final Pattern LABEL = Pattern.compile("[^。！？；.!?;：:]{1,15}[：:]");
    private static final Pattern DEFINITION_PREFIX = Pattern.compile("^定义(?:\\s*[：:]\\s*|\\s+)");
    private static final Pattern EXPLICIT_SUBJECT = Pattern.compile("^[^，、；。！？：:]+?(?:是|称为|叫做|又叫|[：:])");
    private static final List<String> SUBJECTLESS_PREFIXES = List.of("定义", "是指", "称为", "叫做", "又叫");
    private static final List<String> PREDICATE_PREFIXES = List.of("描述", "用于", "表示", "规定", "是", "指", "称为", "叫做", "又叫");
    private static final List<String> BLOCK_NOISE = List.of("复习即可", "仅供参考", "考试题型", "对照PPT");
    private static final List<String> KEYWORDS = List.of("定义", "是指", "称为", "叫做", "又叫",
            "定理", "公式", "性质", "推论", "条件", "表示");

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;

    public QuickRefBuilder(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
    }

    public record Candidate(String content, String evType, String locatorJson) {}

    public List<Candidate> candidates(List<Long> materialIds) {
        List<Candidate> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Long materialId : materialIds) {
            Material material = materialMapper.selectById(materialId);
            if (material == null) {
                continue;
            }
            boolean slide = material.getMaterialType() == MaterialType.SLIDE;
            if (!slide && material.getMaterialType() != MaterialType.LECTURE_PDF) {
                continue;
            }
            SFunction<MaterialBlock, Integer> pageNumber = slide ? MaterialBlock::getSlideNo : MaterialBlock::getPageNo;
            List<MaterialBlock> blocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, materialId)
                    .in(MaterialBlock::getBlockType, "PARAGRAPH", "TITLE", "TABLE")
                    .isNotNull(pageNumber)
                    .orderByAsc(pageNumber)
                    .orderByAsc(MaterialBlock::getBlockIndex));
            String evType = slide ? "SLIDE" : "LECTURE_PAGE";
            String locatorKey = slide ? "slide" : "page";
            for (MaterialBlock block : blocks) {
                String locator = "{\"materialId\":" + materialId + ",\"" + locatorKey + "\":" + pageNumber.apply(block) + "}";
                for (String sentence : candidateSentences(TextNormalizer.normalize(block.getText()))) {
                    if (seen.add(WHITESPACE.matcher(sentence).replaceAll(""))) {
                        candidates.add(new Candidate(sentence, evType, locator));
                        if (candidates.size() == LIMIT) {
                            return candidates;
                        }
                    }
                }
            }
        }
        return candidates;
    }

    private static List<String> candidateSentences(String text) {
        if (text == null) {
            return List.of();
        }
        String compact = WHITESPACE.matcher(text).replaceAll("");
        int length = compact.codePointCount(0, compact.length());
        if (length < 12 || (length < 40 && HEADING.matcher(compact).find())
                || BLOCK_NOISE.stream().anyMatch(compact::contains)) {
            return List.of();
        }
        List<String> sentences = new ArrayList<>(2);
        String label = "";
        for (String line : text.lines().toList()) {
            if (DOT_LEADER.matcher(line).find()) {
                continue;
            }
            String stripped = line.strip();
            if (LABEL.matcher(stripped).matches()) {
                label = stripped;
                continue;
            }
            for (String part : SENTENCE_BOUNDARY.split(stripped)) {
                String sentence = part.strip();
                if (!label.isEmpty() && needsSubject(sentence)) {
                    sentence = label + sentence;
                }
                if (isCandidateSentence(sentence)) {
                    sentences.add(sentence);
                    if (sentences.size() == 2) {
                        return sentences;
                    }
                }
            }
        }
        return sentences;
    }

    private static boolean needsSubject(String sentence) {
        if (SUBJECTLESS_PREFIXES.stream().noneMatch(sentence::startsWith)) {
            return false;
        }
        String definition = DEFINITION_PREFIX.matcher(sentence).replaceFirst("");
        return definition.equals(sentence) || PREDICATE_PREFIXES.stream().anyMatch(definition::startsWith)
                || !EXPLICIT_SUBJECT.matcher(definition).find();
    }

    private static boolean isCandidateSentence(String sentence) {
        int length = sentence.codePointCount(0, sentence.length());
        return length >= 10 && length <= 160 && "：:、）)，,；".indexOf(sentence.charAt(0)) < 0
                && sentence.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)
                && (KEYWORDS.stream().anyMatch(sentence::contains)
                || (length <= 120 && (sentence.contains("=") || sentence.contains("＝"))));
    }
}
