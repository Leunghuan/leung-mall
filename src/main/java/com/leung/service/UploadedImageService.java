package com.leung.service;

import cn.dev33.satoken.exception.NotPermissionException;
import com.leung.auth.AccessService;
import com.leung.config.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import com.leung.entity.UploadedImage;
import com.leung.mapper.UploadedImageMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;

@Service
public class UploadedImageService {
    private final UploadedImageMapper mapper;
    private final AccessService access;
    private final Path root;
    private final long maxBytes;

    public UploadedImageService(UploadedImageMapper mapper, AccessService access,
                               @Value("${leung.image-dir}") String imageDir,
                               @Value("${leung.image-max-bytes:2097152}") long maxBytes) {
        this.mapper = mapper;
        this.access = access;
        this.root = Paths.get(imageDir).toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
    }

    public String upload(MultipartFile file) throws IOException {
        long userId = access.userId();
        if (file.isEmpty() || file.getSize() > maxBytes) {
            throw new BusinessException("图片为空或超过大小限制");
        }
        byte[] bytes = file.getBytes();
        if (bytes.length > maxBytes) {
            throw new BusinessException("图片超过大小限制");
        }
        String suffix = imageSuffix(bytes);
        String id = UUID.randomUUID().toString();
        String name = "/blogs/" + id.charAt(0) + "/" + id.charAt(1) + "/" + id + "." + suffix;
        Path path = checkedPath(name);
        createSafeParent(path);
        Files.write(path, bytes, StandardOpenOption.CREATE_NEW);
        try {
            UploadedImage image = new UploadedImage();
            image.setFileName(name);
            image.setUserId(userId);
            mapper.insert(image);
        } catch (RuntimeException e) {
            Files.deleteIfExists(path);
            throw e;
        }
        return name;
    }

    public void delete(String name) throws IOException {
        Path path = checkedPath(name);
        UploadedImage image = mapper.selectById(name);
        if (image == null) {
            throw new BusinessException("图片记录不存在；历史图片需要管理员人工迁移");
        }
        if (image.getUserId() != access.userId() && !access.isAdmin()) {
            throw new NotPermissionException("image:ownership");
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            checkRealParent(path);
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new BusinessException("图片路径无效");
            }
            Files.delete(path);
        }
        // 删除文件后如果数据库操作失败，重试时仍可根据归属记录完成清理。
        mapper.deleteById(name);
    }

    /** 博客图片允许公开读取，但只有上传服务记录过的文件名才能返回。 */
    public Path readableImage(String name) throws IOException {
        Path path = checkedPath(name);
        UploadedImage image = mapper.selectById(name);
        if (image == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        checkRealParent(path);
        return path;
    }

    private Path checkedPath(String name) {
        if (name == null || !name.matches("/blogs/[0-9a-f]/[0-9a-f]/[0-9a-f-]{36}\\.(png|jpg|gif)")) {
            throw new BusinessException("图片名称无效");
        }
        Path path = root.resolve(name.substring(1)).normalize();
        if (!path.startsWith(root)) {
            throw new BusinessException("图片路径无效");
        }
        return path;
    }

    private void checkRealParent(Path path) throws IOException {
        if (!path.getParent().toRealPath().startsWith(root.toRealPath())) {
            throw new BusinessException("图片目录不能指向存储目录外部");
        }
    }

    private void createSafeParent(Path path) throws IOException {
        Files.createDirectories(root);
        Path realRoot = root.toRealPath();
        Path current = root;
        for (Path segment : root.relativize(path.getParent())) {
            current = current.resolve(segment);
            try {
                Files.createDirectory(current);
            } catch (FileAlreadyExistsException existing) {
                // 在创建下一级目录或写入文件前，先完成下面的路径校验。
            }
            if (!current.toRealPath().startsWith(realRoot)) {
                throw new BusinessException("图片目录不能指向存储目录外部");
            }
        }
    }

    /** 检查文件内容和尺寸，不信任客户端提供的后缀或 MIME 类型。 */
    private String imageSuffix(byte[] bytes) throws IOException {
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new BusinessException("仅支持真实的 PNG、JPEG 或 GIF 图片");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > 4096 || height > 4096
                        || (long) width * height > 16_000_000) {
                    throw new BusinessException("图片尺寸超过限制");
                }
                if ("jpeg".equals(format)) {
                    return "jpg";
                }
                if ("png".equals(format) || "gif".equals(format)) {
                    return format;
                }
                throw new BusinessException("不支持该图片类型");
            } finally {
                reader.dispose();
            }
        } catch (IOException malformedImage) {
            throw new BusinessException("图片内容损坏或不是有效图片", malformedImage);
        }
    }
}
