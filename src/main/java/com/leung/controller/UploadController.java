package com.leung.controller;

import com.leung.dto.Result;
import com.leung.service.UploadedImageService;
import com.leung.auth.AnonymousAccess;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

@RestController
@RequestMapping("upload")
public class UploadController {

    private final UploadedImageService images;

    public UploadController(UploadedImageService images) {
        this.images = images;
    }

    @PostMapping("blog")
    public Result uploadImage(@RequestParam("file") MultipartFile image) throws IOException {
        return Result.ok(images.upload(image));
    }

    @DeleteMapping("/blog")
    public Result deleteBlogImg(@RequestParam("name") String filename) throws IOException {
        images.delete(filename);
        return Result.ok();
    }

    @AnonymousAccess
    @GetMapping("/images/{first}/{second}/{file:.+}")
    public ResponseEntity<Resource> read(@PathVariable String first, @PathVariable String second,
                                         @PathVariable String file) throws IOException {
        java.nio.file.Path path = images.readableImage("/blogs/" + first + "/" + second + "/" + file);
        MediaType type = file.endsWith(".png") ? MediaType.IMAGE_PNG
                : file.endsWith(".gif") ? MediaType.IMAGE_GIF : MediaType.IMAGE_JPEG;
        return ResponseEntity.ok().contentType(type).header("X-Content-Type-Options", "nosniff")
                .body(new FileSystemResource(path));
    }
}
