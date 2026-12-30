package com.wechat.ferry.controller;

import com.wechat.ferry.control.file.FileTransferResult;
import com.wechat.ferry.control.file.RobotControlFileService;
import com.wechat.ferry.entity.TResponse;
import com.wechat.ferry.enums.ResponseCodeEnum;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Api(tags = "机器人 v1 文件传输")
@RestController
@RequestMapping("/api/admin")
public class RobotControlFileController {

    private final RobotControlFileService fileService;

    public RobotControlFileController(RobotControlFileService fileService) {
        this.fileService = fileService;
    }

    @ApiOperation("通过 v1 文件协议上传文件到指定机器人，返回客户端签发的 fileId")
    @PostMapping(value = "/robots/{clientId}/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public TResponse<FileTransferResult> uploadFileToRobot(@PathVariable String clientId,
                                                           @RequestPart("file") MultipartFile file,
                                                           @RequestParam(required = false) String mimeType)
        throws IOException {
        String resolvedMimeType = StringUtils.defaultIfBlank(mimeType, file.getContentType());
        FileTransferResult result = fileService.sendFileToClient(
            clientId,
            file.getOriginalFilename(),
            resolvedMimeType,
            file.getBytes(),
            null
        );
        return TResponse.ok(ResponseCodeEnum.SUCCESS, result);
    }

    @ApiOperation("下载客户端通过 v1 文件协议回传的截图或文件")
    @GetMapping("/control-files/{fileId}")
    public ResponseEntity<Resource> downloadFile(@PathVariable String fileId) {
        RobotControlFileService.DownloadedFile downloaded = fileService.loadFile(fileId);
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(downloaded.getMetadata().getMimeType());
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        ContentDisposition disposition = ContentDisposition.attachment()
            .filename(downloaded.getMetadata().getFileName(), StandardCharsets.UTF_8)
            .build();
        return ResponseEntity.ok()
            .contentType(mediaType)
            .contentLength(downloaded.getMetadata().getSizeBytes())
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
            .body(new FileSystemResource(downloaded.getPath()));
    }
}
