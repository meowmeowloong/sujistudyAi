package com.sujistudy.controller;

import com.sujistudy.auth.UserContext;
import com.sujistudy.ilearn.CaptchaImage;
import com.sujistudy.ilearn.IlearnCourse;
import com.sujistudy.ilearn.IlearnImportJob;
import com.sujistudy.ilearn.IlearnImportJobNotFoundException;
import com.sujistudy.ilearn.IlearnRecord;
import com.sujistudy.ilearn.IlearnService;
import com.sujistudy.ilearn.IlearnSessionExpiredException;
import com.sujistudy.ilearn.IlearnSessionView;
import com.sujistudy.ilearn.IlearnTerm;
import com.sujistudy.ilearn.ImportLectureResult;
import com.sujistudy.ilearn.LoginResult;
import com.sujistudy.ilearn.QrLoginPollResult;
import com.sujistudy.ilearn.QrLoginStartResult;
import com.sujistudy.ilearn.WechatCodeResult;
import com.sujistudy.videoimport.VideoImportException;
import com.sujistudy.videoimport.VideoImportUnsupportedException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ilearn")
public class IlearnController {

    private final IlearnService ilearnService;

    public IlearnController(IlearnService ilearnService) {
        this.ilearnService = ilearnService;
    }

    @GetMapping("/session")
    public IlearnSessionView session() {
        return ilearnService.getSession(UserContext.require());
    }

    @PostMapping("/login")
    public LoginResult login(@RequestBody LoginRequest request) {
        return ilearnService.login(UserContext.require(), request.username(), request.password());
    }

    @GetMapping("/captcha")
    public ResponseEntity<byte[]> captcha() {
        CaptchaImage image = ilearnService.fetchCaptcha(UserContext.require());
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(image.contentType());
        } catch (IllegalArgumentException exception) {
            mediaType = MediaType.IMAGE_JPEG;
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .contentType(mediaType)
                .body(image.bytes());
    }

    @PostMapping("/wechat-code")
    public WechatCodeResult requestWechatCode(@RequestBody WechatCodeRequest request) {
        return ilearnService.requestWechatCode(UserContext.require(), request.imageCaptcha());
    }

    @PostMapping("/login/verify")
    public LoginResult verifyWechatLogin(@RequestBody VerifyWechatRequest request) {
        return ilearnService.verifyWechatLogin(UserContext.require(), request.imageCaptcha(), request.wechatCode());
    }

    @PostMapping("/qr-login/start")
    public QrLoginStartResult startQrLogin() {
        return ilearnService.startQrLogin(UserContext.require());
    }

    @GetMapping("/qr-login/{uuid}")
    public ResponseEntity<QrLoginPollResult> pollQrLogin(@PathVariable("uuid") String uuid) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ilearnService.pollQrLogin(UserContext.require(), uuid));
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout() {
        ilearnService.logout(UserContext.require());
    }

    @GetMapping("/terms")
    public List<IlearnTerm> terms() {
        return ilearnService.listTerms(UserContext.require());
    }

    @GetMapping("/courses")
    public List<IlearnCourse> courses(@RequestParam("year") String year, @RequestParam("term") String term) {
        return ilearnService.listCourses(UserContext.require(), year, term);
    }

    @GetMapping("/courses/{classId}/records")
    public List<IlearnRecord> records(@PathVariable("classId") String classId,
                                      @RequestParam("termId") String termId) {
        return ilearnService.listRecords(UserContext.require(), termId, classId);
    }

    @PostMapping("/import-video")
    @ResponseStatus(HttpStatus.CREATED)
    public ImportLectureResult importVideo(@RequestBody ImportLectureRequest request) {
        boolean useSubtitle = request.usePlatformSubtitle() == null || request.usePlatformSubtitle();
        return ilearnService.importLectureVideo(
                UserContext.require(),
                request.resourceId(),
                request.title(),
                request.perspective(),
                useSubtitle);
    }

    @PostMapping("/import")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> startImport(@RequestBody ImportLectureRequest request) {
        boolean useSubtitle = request.usePlatformSubtitle() == null || request.usePlatformSubtitle();
        String jobId = ilearnService.startImportJob(
                UserContext.require(),
                request.resourceId(),
                request.title(),
                request.perspective(),
                useSubtitle);
        return Map.of("jobId", jobId);
    }

    @GetMapping("/import/jobs/{jobId}")
    public IlearnImportJob.ImportJobView importJob(@PathVariable("jobId") String jobId) {
        return ilearnService.getImportJob(UserContext.require(), jobId);
    }

    @ExceptionHandler(IlearnImportJobNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> importJobNotFound(IlearnImportJobNotFoundException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(VideoImportUnsupportedException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> unsupported(VideoImportUnsupportedException exception) {
        return Map.of("error", exception.getMessage());
    }

    @ExceptionHandler(IlearnSessionExpiredException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> sessionExpired(IlearnSessionExpiredException exception) {
        String message = exception.getMessage();
        return Map.of(
                "error", message == null || message.isBlank() ? "学在吉大会话已过期，请重新登录" : message,
                "code", "ILEARN_SESSION_EXPIRED");
    }

    @ExceptionHandler({VideoImportException.class, IllegalArgumentException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid(RuntimeException exception) {
        String message = exception.getMessage();
        return Map.of("error", message == null || message.isBlank() ? "学在吉大操作失败" : message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidRequestBody() {
        return Map.of("error", "请求体必须是有效的 JSON 对象");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> missingParameter(MissingServletRequestParameterException exception) {
        return Map.of("error", "缺少必要参数：" + exception.getParameterName());
    }

    public record LoginRequest(String username, String password) {
    }

    public record WechatCodeRequest(String imageCaptcha) {
    }

    public record VerifyWechatRequest(String imageCaptcha, String wechatCode) {
    }

    public record ImportLectureRequest(String resourceId, String title, String perspective, Boolean usePlatformSubtitle) {
    }
}
