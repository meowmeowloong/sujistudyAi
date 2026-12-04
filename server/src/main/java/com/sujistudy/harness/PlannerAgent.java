package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.extract.TextNormalizer;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class PlannerAgent implements HarnessAgent {
    private static final int MAX_CONTEXT_LENGTH = 30_000;
    private static final int MAX_LECTURE_LENGTH = 12_000;
    private static final int MAX_QUESTION_LENGTH = 6_000;
    private static final int MAX_QUESTIONS_PER_MATERIAL = 60;

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final QuestionMapper questionMapper;
    private final VideoSegmentMapper videoSegmentMapper;
    private final VideoFrameMapper videoFrameMapper;
    private final LlmSupport llmSupport;

    public PlannerAgent(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                        QuestionMapper questionMapper, VideoSegmentMapper videoSegmentMapper,
                        VideoFrameMapper videoFrameMapper, LlmSupport llmSupport) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.questionMapper = questionMapper;
        this.videoSegmentMapper = videoSegmentMapper;
        this.videoFrameMapper = videoFrameMapper;
        this.llmSupport = llmSupport;
    }

    @Override
    public AgentRole role() {
        return AgentRole.PLANNER;
    }

    @Override
    public String execute(HarnessContext ctx) {
        StringBuilder context = new StringBuilder();
        for (Long id : ctx.materialIds()) {
            if (context.length() >= MAX_CONTEXT_LENGTH) {
                break;
            }
            Material material = materialMapper.selectById(id);
            if (material == null) {
                continue;
            }

            MaterialType type = material.getMaterialType();
            if (type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE) {
                StringBuilder text = new StringBuilder();
                for (MaterialBlock block : materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                        .eq(MaterialBlock::getMaterialId, id).orderByAsc(MaterialBlock::getBlockIndex))) {
                    String blockText = TextNormalizer.normalize(block.getText());
                    if (blockText != null && !blockText.isBlank()) {
                        appendLine(text, blockText, MAX_LECTURE_LENGTH);
                        if (text.length() >= MAX_LECTURE_LENGTH) {
                            break;
                        }
                    }
                }
                context.append("\n[讲义 materialId=").append(id).append("]\n").append(text);
            } else if (type == MaterialType.QUIZ || type == MaterialType.PAST_EXAM
                    || type == MaterialType.ASSIGNMENT) {
                StringBuilder text = new StringBuilder();
                List<Question> questions = questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                        .eq(Question::getMaterialId, id).orderByAsc(Question::getBlockIndex));
                for (Question question : questions.subList(0, Math.min(MAX_QUESTIONS_PER_MATERIAL, questions.size()))) {
                    String stem = TextNormalizer.normalize(question.getStem());
                    appendLine(text, "题号:" + question.getQuestionNo() + " 题干:" + stem, MAX_QUESTION_LENGTH);
                    if (text.length() >= MAX_QUESTION_LENGTH) {
                        break;
                    }
                }
                context.append("\n[题库 materialId=").append(id).append("]\n").append(text);
            } else if (type == MaterialType.VIDEO) {
                context.append("\n[视频 materialId=").append(id).append("]\n").append(videoText(id));
            }
        }

        String prompt = "你是备考资料整理助手。仅依据下面的材料，整理出 20 到 30 个考点，并按章节分组。"
                + "只输出严格 JSON，不要代码块：{\"sections\":[{\"title\":\"章节名\",\"points\":[\"考点1\",\"考点2\"]}]}。"
                + "考点应是可复习的知识单元，不要把单道计算例题列为考点。"
                + "每个考点只描述一个知识单元，禁止用「与」「和」「及」「、」把两个独立概念拼成一个考点"
                + "（如「交换方式与时延计算」）；需要对比的概念留给易错辨析。"
                + "每个考点名称为 6 到 18 个字，尽量覆盖材料的主要章节。材料：\n"
                + context.substring(0, Math.min(context.length(), MAX_CONTEXT_LENGTH));
        JsonNode root = llmSupport.completeJson(prompt);
        List<Map<String, String>> outline = new ArrayList<>();
        for (JsonNode section : root.path("sections")) {
            String title = section.path("title").asText("");
            JsonNode points = section.path("points");
            if (title.isBlank() || !points.isArray()) {
                continue;
            }
            for (JsonNode point : points) {
                if (point.isTextual() && !point.textValue().isBlank()) {
                    outline.add(Map.of("section", title, "point", point.textValue()));
                }
            }
        }
        if (outline.isEmpty()) {
            throw new IllegalStateException("Planner 未产出有效大纲");
        }

        ctx.putState("outline", outline);
        try {
            return new ObjectMapper().writeValueAsString(outline);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outline", e);
        }
    }

    private StringBuilder videoText(Long id) {
        StringBuilder text = new StringBuilder();
        for (VideoSegment segment : videoSegmentMapper.selectList(Wrappers.<VideoSegment>lambdaQuery()
                .eq(VideoSegment::getMaterialId, id).orderByAsc(VideoSegment::getStartMs))) {
            String segmentText = TextNormalizer.normalize(segment.getText());
            if (segmentText != null && !segmentText.isBlank()) {
                appendLine(text, "语音 " + formatTimestamp(segment.getStartMs()) + "-"
                        + formatTimestamp(segment.getEndMs()) + " " + segmentText, MAX_LECTURE_LENGTH);
                if (text.length() >= MAX_LECTURE_LENGTH) {
                    return text;
                }
            }
        }
        for (VideoFrame frame : videoFrameMapper.selectList(Wrappers.<VideoFrame>lambdaQuery()
                .eq(VideoFrame::getMaterialId, id).orderByAsc(VideoFrame::getTsMs))) {
            String frameText = TextNormalizer.normalize(frame.getText());
            if (frameText != null && !frameText.isBlank()) {
                appendLine(text, "画面 " + formatTimestamp(frame.getTsMs()) + " " + frameText, MAX_LECTURE_LENGTH);
                if (text.length() >= MAX_LECTURE_LENGTH) {
                    break;
                }
            }
        }
        return text;
    }

    private static String formatTimestamp(long millis) {
        long seconds = millis / 1_000;
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static void appendLine(StringBuilder text, String line, int limit) {
        if (!text.isEmpty()) {
            text.append('\n');
        }
        text.append(line, 0, Math.min(line.length(), limit - text.length()));
    }
}
