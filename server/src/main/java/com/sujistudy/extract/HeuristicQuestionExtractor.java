package com.sujistudy.extract;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class HeuristicQuestionExtractor implements QuestionExtractor {

    private static final String DETAILS_MARKER = "## 题目明细";
    private static final Pattern QUIZ = Pattern.compile("^\\*\\*\\s*(\\d+)\\s*[.、]\\s*(.+?)\\s*\\*\\*$");
    private static final Pattern CIRCLED = Pattern.compile("^>\\s*\\*\\*\\s*([①-⑳])\\s*(.*)$");
    private static final Pattern PARENTHESIZED = Pattern.compile("^>\\s*\\*\\*\\s*（\\s*(\\d+)\\s*）\\s*(.*)$");
    private static final Pattern PLAIN = Pattern.compile("^(\\d+)\\s*[.、]\\s*(.+)$");
    private static final Pattern BULLET_OPTION = Pattern.compile("^[-*]\\s*([A-Da-d])\\s*[.、)]\\s*(.+)$");
    private static final Pattern PLAIN_OPTION = Pattern.compile("^([A-D])\\s*[.、]\\s*(.+)$");
    private static final Pattern ANSWER = Pattern.compile("答案[：:]\\s*\\**\\s*([A-Da-d]+)");
    private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\(([^)]+)\\)");
    private static final Pattern LEADING_BOLD = Pattern.compile("^\\*\\*(.+?)\\*\\*");
    private static final Pattern MARKED_EXAMPLE = Pattern.compile(
            "^(?:#{1,6}\\h+)?例(?:题)?\\h*(?:(\\d+)(?:\\h*[.．、:：)）]\\h*|\\h+|$)|[:：]\\h*)(.*)$");
    private static final Pattern NUMBERED_EXAMPLE = Pattern.compile("^(\\d+)\\h*(?:[.．](?!\\d)|[、)）])\\h*(.*)$");
    private static final Pattern EXAMPLE_SOLUTION = Pattern.compile("^(?:参考答案|答案|解答|解析|解|答|计算)\\h*[:：]");
    private static final Pattern INLINE_EXAMPLE_SOLUTION = Pattern.compile("(?<=[\\h?？。；;])(?:参考答案|答案|解答|解析)\\h*[:：]");
    private static final Pattern QUESTION_STEM = Pattern.compile("[?？]|^(?:(?:请|试)\\h*)?"
            + "(?:求|计算(?!机|方法|公式)|说明(?!书)|简述|解释(?!器)|证明|判断(?!条件|标准)"
            + "|写出|画出|列出|分析(?!方法)|比较(?!运算))(?![的型性]|\\h*[:：])"
            + "|[，,；;]\\h*(?:求|试求|请计算|试计算|计算(?:其|该))(?!\\h*[:：])"
            + "|^(?i:calculate|explain|describe|determine|prove|compare|identify|solve)\\b");

    @Override
    public List<ExtractedQuestion> extract(String text) {
        int marker = text.indexOf(DETAILS_MARKER);
        String details = marker < 0 ? text : text.substring(marker + DETAILS_MARKER.length());
        List<QuestionBuilder> questions = new ArrayList<>();
        List<String> pendingImages = new ArrayList<>();
        String section = null;
        QuestionBuilder current = null;

        for (String originalLine : details.split("\\R")) {
            String line = originalLine.strip();
            if (line.startsWith("#")) {
                section = line.replaceFirst("^#+[\\p{javaWhitespace}*]*", "")
                        .replaceFirst("[\\p{javaWhitespace}*:：]+$", "");
            }

            QuestionBuilder next = parseHeader(line, section);
            if (next != null) {
                current = next;
                current.imageRefs.addAll(pendingImages);
                pendingImages.clear();
                questions.add(current);
            } else if (current != null) {
                addOption(current, line);
            }

            Matcher answer = ANSWER.matcher(line);
            if (current != null && answer.find()) {
                current.answer = answer.group(1).toUpperCase(Locale.ROOT);
            }

            Matcher image = IMAGE.matcher(originalLine);
            List<String> imageRefs = current == null ? pendingImages : current.imageRefs;
            while (image.find()) {
                imageRefs.add(image.group(1).strip().split("\\s+", 2)[0]);
            }
        }

        List<ExtractedQuestion> result = new ArrayList<>(questions.size());
        for (QuestionBuilder question : questions) {
            result.add(question.build(result.size()));
        }
        return result;
    }

    public List<ExtractedQuestion> extractExamples(String text) {
        List<ExtractedQuestion> result = new ArrayList<>();
        QuestionBuilder current = null;
        boolean marked = false;
        boolean readingStem = false;

        for (String originalLine : text.split("\\R")) {
            String line = LEADING_BOLD.matcher(originalLine.strip()).replaceFirst("$1").strip();
            if (IMAGE.matcher(line).matches()) {
                continue;
            }
            Matcher inlineSolution = INLINE_EXAMPLE_SOLUTION.matcher(line);
            boolean hasInlineSolution = inlineSolution.find();
            if (hasInlineSolution) {
                line = line.substring(0, inlineSolution.start()).stripTrailing();
            }
            Matcher header = MARKED_EXAMPLE.matcher(line);
            boolean markedHeader = header.matches();
            if (!markedHeader) {
                header = NUMBERED_EXAMPLE.matcher(line);
            }
            if (markedHeader || header.matches()) {
                addExample(result, current, marked);
                String number = header.group(1);
                current = new QuestionBuilder(number == null ? Integer.toString(result.size() + 1) : number,
                        "UNKNOWN", null, header.group(2));
                marked = markedHeader;
                readingStem = marked;
            } else if (current != null) {
                if (line.startsWith("#") || EXAMPLE_SOLUTION.matcher(line).find()) {
                    addExample(result, current, marked);
                    current = null;
                } else if (line.isEmpty()) {
                    if (!current.stem.isEmpty()) {
                        readingStem = false;
                    }
                } else if (addOption(current, line)) {
                    readingStem = false;
                } else if (readingStem) {
                    current.appendStem(line);
                }
            }
            if (hasInlineSolution) {
                addExample(result, current, marked);
                current = null;
            }
        }
        addExample(result, current, marked);
        return result;
    }

    private static void addExample(List<ExtractedQuestion> result, QuestionBuilder question, boolean marked) {
        if (question != null && (marked || question.options.size() >= 2 || QUESTION_STEM.matcher(question.stem).find())) {
            result.add(question.build(result.size()));
        }
    }

    private static boolean addOption(QuestionBuilder question, String line) {
        Matcher option = BULLET_OPTION.matcher(line);
        if (!option.matches() && !(option = PLAIN_OPTION.matcher(line)).matches()) {
            return false;
        }
        question.options.add(new Option(option.group(1).toUpperCase(Locale.ROOT), option.group(2).strip()));
        question.questionType = "CHOICE";
        return true;
    }

    private static QuestionBuilder parseHeader(String line, String section) {
        Matcher match = QUIZ.matcher(line);
        if (match.matches()) {
            return new QuestionBuilder(match.group(1), "CHOICE", section, match.group(2));
        }

        match = CIRCLED.matcher(line);
        if (match.matches()) {
            String stem = stripClosingBold(match.group(2));
            return stem.length() < 6 ? null : new QuestionBuilder(match.group(1), "SHORT", section, stem);
        }

        match = PARENTHESIZED.matcher(line);
        if (match.matches()) {
            String stem = stripClosingBold(match.group(2));
            return stem.length() < 6 ? null
                    : new QuestionBuilder("（" + match.group(1) + "）", "COMPREHENSIVE", section, stem);
        }

        match = PLAIN.matcher(line);
        if (match.matches() && match.group(2).strip().length() >= 6) {
            return new QuestionBuilder(match.group(1), "UNKNOWN", section, match.group(2));
        }
        return null;
    }

    private static String stripClosingBold(String stem) {
        return stem.replaceFirst("[\\p{javaWhitespace}*]+$", "");
    }

    private static final class QuestionBuilder {
        private final String questionNo;
        private final String section;
        private final StringBuilder stem;
        private final List<Option> options = new ArrayList<>();
        private final List<String> imageRefs = new ArrayList<>();
        private String questionType;
        private String answer;

        private QuestionBuilder(String questionNo, String questionType, String section, String stem) {
            this.questionNo = questionNo;
            this.questionType = questionType;
            this.section = section;
            this.stem = new StringBuilder(stem.strip());
        }

        private void appendStem(String line) {
            if (!stem.isEmpty()) {
                stem.append('\n');
            }
            stem.append(line);
        }

        private ExtractedQuestion build(int blockIndex) {
            return new ExtractedQuestion(questionNo, questionType, section, TextNormalizer.normalize(stem.toString()),
                    List.copyOf(options), answer, List.copyOf(imageRefs), null, null, blockIndex);
        }
    }
}
