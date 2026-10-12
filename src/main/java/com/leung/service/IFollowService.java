package com.leung.service;

import com.leung.dto.Result;
import com.leung.entity.Follow;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 */
public interface IFollowService extends IService<Follow> {

    Result follow(Long followUserID, Boolean isFollow);

    Result isFollow(Long followUserID);

    Result followCommons(Long id);
}
