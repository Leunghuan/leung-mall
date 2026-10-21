package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 上传图片及其归属，创建时间由数据库默认值生成。 */
@Data
@TableName("tb_uploaded_image")
public class UploadedImage {
    @TableId(type = IdType.INPUT)
    private String fileName;
    private Long userId;
}
