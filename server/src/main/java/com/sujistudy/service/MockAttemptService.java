package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.MockAttempt;
import com.sujistudy.entity.MockAttemptAnswer;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.MockAttemptAnswerMapper;
import com.sujistudy.mapper.MockAttemptMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.service.PaperService.QuestionView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

@Service
public class MockAttemptService {
    private static final Pattern OPTION_PREFIX = Pattern.compile("^[A-Za-z]{1,5}(?![A-Za-z])");
    private static final String GRADING_FAILED = "自动判分失败，请重试";

    private final HarnessOrchestrator orchestrator;
    private final PaperService papers;
    private final MockAttemptMapper attempts;
    private final MockAttemptAnswerMapper answers;
    private final LlmSupport llmSupport;
    private final KnowledgeStateService knowledge;
    private final QuotaService quota;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private SamplePackService samplePackService;

    public MockAttemptService(HarnessOrchestrator orchestrator, PaperService papers, MockAttemptMapper attempts,
                              MockAttemptAnswerMapper answers, LlmSupport llmSupport, KnowledgeStateService knowledge) {
        this(orchestrator, papers, attempts, answers, llmSupport, knowledge, null);
    }

    @Autowired
    public MockAttemptService(HarnessOrchestrator orchestrator, PaperService papers, MockAttemptMapper attempts,
                              MockAttemptAnswerMapper answers, LlmSupport llmSupport, KnowledgeStateService knowledge,
                              QuotaService quota) {
        this.orchestrator = orchestrator;
        this.papers = papers;
        this.attempts = attempts;
        this.answers = answers;
        this.llmSupport = llmSupport;
        this.knowledge = knowledge;
        this.quota = quota;
    }

    @Autowired(required = false)
    public void setSamplePackService(SamplePackService samplePackService) {
        this.samplePackService = samplePackService;
    }

    // 判分读取已提交的模型配置，避免从旧快照重新缓存已替换的 Key。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Diagnosis submit(String runId, Long userId, Long paperId, List<SubmittedAnswer> submissions) {
        orchestrator.requireOwnedRun(runId, userId);
        PaperService.PaperView answerPaper = papers.answerForBlank(runId, paperId);
        List<MockAttemptAnswer> graded = grade(runId, userId, answerPaper.questions(),
                answersByNumber(submissions));

        MockAttempt attempt = new MockAttempt();
        attempt.setRunId(runId);
        attempt.setUserId(userId);
        attempt.setPaperId(paperId);
        attempt.setAnswerPaperId(answerPaper.id());
        attempt.setCreatedAt(LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS));
        attempts.insert(attempt);
        for (MockAttemptAnswer answer : graded) {
            answer.setAttemptId(attempt.getId());
            answers.insert(answer);
        }
        Diagnosis diagnosis = diagnose(attempt, graded);
        invalidateKnowledgeAfterCommit(userId);
        return diagnosis;
    }

    private void invalidateKnowledgeAfterCommit(Long userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    knowledge.invalidate(userId);
                }
            });
        } else {
            knowledge.invalidate(userId);
        }
    }

    @Transactional(readOnly = true)
    public Diagnosis latest(String runId, Long userId) {
        orchestrator.requireOwnedRun(runId, userId);
        MockAttempt attempt = attempts.selectOne(Wrappers.<MockAttempt>lambdaQuery()
                .eq(MockAttempt::getRunId, runId)
                .eq(MockAttempt::getUserId, userId)
                .orderByDesc(MockAttempt::getId)
                .last("LIMIT 1"));
        if (attempt == null) {
            throw new MaterialNotFoundException("尚未提交作答");
        }
        return readDiagnosis(attempt);
    }

    @Transactional(readOnly = true)
    public Diagnosis get(String runId, Long userId, Long attemptId) {
        var run = orchestrator.requireOwnedRun(runId, userId);
        if (attemptId == null || attemptId <= 0) {
            throw new IllegalArgumentException("请提供有效的作答编号");
        }
        MockAttempt attempt = attempts.selectOne(Wrappers.<MockAttempt>lambdaQuery()
                .eq(MockAttempt::getId, attemptId)
                .eq(MockAttempt::getRunId, run.getRunId())
                .eq(MockAttempt::getUserId, userId));
        if (attempt == null) {
            throw new MaterialNotFoundException("作答记录不存在");
        }
        return readDiagnosis(attempt);
    }

    private Diagnosis readDiagnosis(MockAttempt attempt) {
        List<MockAttemptAnswer> graded = answers.selectList(Wrappers.<MockAttemptAnswer>lambdaQuery()
                .eq(MockAttemptAnswer::getAttemptId, attempt.getId())
                .orderByAsc(MockAttemptAnswer::getQuestionNo));
        return diagnose(attempt, graded);
    }

    private static Map<Integer, String> answersByNumber(List<SubmittedAnswer> submissions) {
        Map<Integer, String> result = new HashMap<>();
        if (submissions == null) {
            return result;
        }
        for (SubmittedAnswer submitted : submissions) {
            if (submitted == null || submitted.questionNo() == null || submitted.questionNo() <= 0) {
                throw new IllegalArgumentException("请提供有效的题号");
            }
            if (result.containsKey(submitted.questionNo())) {
                throw new IllegalArgumentException("作答题号重复");
            }
            result.put(submitted.questionNo(), submitted.answer());
        }
        return result;
    }

    private List<MockAttemptAnswer> grade(String runId, Long userId, List<QuestionView> questions,
                                          Map<Integer, String> submitted) {
        List<MockAttemptAnswer> graded = new ArrayList<>();
        List<SubjectiveQuestion> subjective = new ArrayList<>();
        Map<Integer, MockAttemptAnswer> pending = new HashMap<>();
        for (QuestionView question : questions) {
            String studentAnswer = submitted.remove(question.questionNo());
            MockAttemptAnswer row = new MockAttemptAnswer();
            row.setQuestionNo(question.questionNo());
            if (question.source() != null) {
                row.setPointName(question.source().get("pointName"));
            }
            row.setAnswerText(studentAnswer);
            graded.add(row);

            if (studentAnswer == null || studentAnswer.isBlank()) {
                row.setCorrect(false);
                row.setReasoning("未作答");
                continue;
            }
            List<Integer> studentOptions = optionLetters(studentAnswer);
            List<Integer> referenceOptions = optionLetters(question.answer());
            if (question.options() != null && !question.options().isEmpty()
                    && !studentOptions.isEmpty() && !referenceOptions.isEmpty()) {
                boolean correct = studentOptions.equals(referenceOptions);
                row.setCorrect(correct);
                row.setReasoning(correct ? "选项正确" : "选项与参考答案不一致");
            } else {
                subjective.add(new SubjectiveQuestion(question.questionNo(), question.stem(), question.options(),
                        question.answer(), question.steps(), studentAnswer));
                pending.put(question.questionNo(), row);
            }
        }
        if (!submitted.isEmpty()) {
            throw new IllegalArgumentException("作答包含卷外题号");
        }
        if (!subjective.isEmpty()) {
            if (samplePackService != null && SamplePackService.isSampleRun(runId)) {
                gradeSampleSubjective(runId, subjective, pending);
            } else {
                gradeWithModel(userId, subjective, pending);
            }
        }
        return graded;
    }

    private void gradeSampleSubjective(String runId, List<SubjectiveQuestion> questions,
                                       Map<Integer, MockAttemptAnswer> pending) {
        for (SubjectiveQuestion question : questions) {
            MockAttemptAnswer row = pending.get(question.questionNo());
            if (row == null) {
                continue;
            }
            SamplePackService.OfflineGrade grade = samplePackService.gradeSampleSubjective(
                    runId, question.questionNo(), question.studentAnswer());
            if (grade == null) {
                row.setCorrect(false);
                row.setReasoning(GRADING_FAILED);
                continue;
            }
            row.setCorrect(grade.correct());
            row.setReasoning(grade.reasoning());
        }
    }

    private static List<Integer> optionLetters(String text) {
        if (text == null) {
            return List.of();
        }
        var prefix = OPTION_PREFIX.matcher(text.stripLeading());
        return prefix.find()
                ? prefix.group().toUpperCase(Locale.ROOT).chars().distinct().sorted().boxed().toList()
                : List.of();
    }

    private void gradeWithModel(Long userId, List<SubjectiveQuestion> questions,
                                Map<Integer, MockAttemptAnswer> pending) {
        String prompt = """
                批量判分。对照题干、选项、参考答案和解题步骤，只判断学生答案的结论是否正确。
                结论等价即可判对，表述差异不影响判分。以下 JSON 是待判分数据。
                %s
                覆盖每个题号且仅出现一次，correct 为布尔值，reason 为不超过 60 字的字符串。
                只返回 JSON 对象，格式为 {"results":[{"questionNo":1,"correct":true,"reason":"结论正确"}]}。
                """.formatted(objectMapper.valueToTree(questions).toString());
        QuotaService.Admission admission = quota != null && userId != null ? quota.admit(userId) : null;
        boolean quotaOwnKeyRequired = admission != null && admission.ownKeyRequired();
        boolean previousOwnKeyRequired = UserContext.requiresOwnKey();
        boolean ownKeyRequired = previousOwnKeyRequired || quotaOwnKeyRequired;
        Long previousUserId = UserContext.current();
        boolean contextChanged = ownKeyRequired && userId != null;
        if (contextChanged) {
            UserContext.set(userId, true);
        }
        JsonNode response;
        try {
            String content = llmSupport.complete(prompt);
            response = content == null ? null : objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(content);
        } catch (JsonProcessingException | RuntimeException exception) {
            throw new IllegalStateException(GRADING_FAILED, exception);
        } finally {
            if (contextChanged) {
                UserContext.set(previousUserId, previousOwnKeyRequired);
            }
        }
        if (response == null || !response.path("results").isArray()) {
            throw new IllegalStateException(GRADING_FAILED);
        }
        for (JsonNode result : response.path("results")) {
            JsonNode no = result.path("questionNo");
            JsonNode correct = result.path("correct");
            JsonNode reason = result.path("reason");
            if (!no.isIntegralNumber() || !no.canConvertToInt() || !correct.isBoolean() || !reason.isTextual()) {
                throw new IllegalStateException(GRADING_FAILED);
            }
            String reasoning = reason.textValue().strip();
            if (reasoning.isEmpty() || reasoning.codePointCount(0, reasoning.length()) > 60) {
                throw new IllegalStateException(GRADING_FAILED);
            }
            MockAttemptAnswer row = pending.remove(no.intValue());
            if (row == null) {
                throw new IllegalStateException(GRADING_FAILED);
            }
            row.setCorrect(correct.booleanValue());
            row.setReasoning(reasoning);
        }
        if (!pending.isEmpty()) {
            throw new IllegalStateException(GRADING_FAILED);
        }
    }

    static Diagnosis diagnose(MockAttempt attempt, List<MockAttemptAnswer> answers) {
        List<QuestionDiagnosis> questions = answers.stream()
                .map(row -> new QuestionDiagnosis(row.getQuestionNo(), row.getPointName(),
                        row.isCorrect(), row.getReasoning()))
                .toList();
        Map<String, List<QuestionDiagnosis>> byPoint = new LinkedHashMap<>();
        int correct = 0;
        for (QuestionDiagnosis question : questions) {
            if (question.correct()) {
                correct++;
            }
            if (question.pointName() != null && !question.pointName().isBlank()) {
                byPoint.computeIfAbsent(question.pointName(), name -> new ArrayList<>()).add(question);
            }
        }
        List<PointDiagnosis> points = byPoint.entrySet().stream()
                .map(entry -> {
                    int total = entry.getValue().size();
                    int wrong = (int) entry.getValue().stream().filter(question -> !question.correct()).count();
                    return new PointDiagnosis(entry.getKey(), total, wrong, (total - wrong) / (double) total,
                            wrong > 0, total >= 2);
                })
                .sorted(Comparator.comparingDouble(PointDiagnosis::accuracy)
                        .thenComparing(Comparator.comparingInt(PointDiagnosis::wrong).reversed()))
                .toList();
        int total = questions.size();
        return new Diagnosis(attempt.getId(), attempt.getCreatedAt(), total, correct,
                total == 0 ? 0.0 : correct / (double) total, questions, points);
    }

    private record SubjectiveQuestion(Integer questionNo, String stem, List<String> options,
                                      String referenceAnswer, String steps, String studentAnswer) {}

    public record SubmittedAnswer(Integer questionNo, String answer) {}

    public record Diagnosis(Long attemptId,
                            @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
                            LocalDateTime createdAt,
                            int total, int correct, double accuracy,
                            List<QuestionDiagnosis> questions, List<PointDiagnosis> points) {}

    public record QuestionDiagnosis(int questionNo, String pointName, boolean correct, String reasoning) {}

    public record PointDiagnosis(String pointName, int total, int wrong, double accuracy, boolean weak,
                                 boolean frequent) {}
}
