package com.leung.controller;


import com.leung.dto.Result;
import com.leung.service.IFollowService;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 */
@RestController
@RequestMapping("/follow")
public class FollowController {
    @Resource
    private IFollowService followService;

    @PutMapping("/{id}/{isFollow}")
    public Result follow(@PathVariable("id")Long followUserID,@PathVariable("isFollow")Boolean isFollow){
        return followService.follow(followUserID,isFollow);
    }

    @GetMapping("or/not/{id}")
    public Result isFollow(@PathVariable("id")Long followUserID){
        return followService.isFollow(followUserID);
    }

    @GetMapping("/common/{id}")
    public Result followCommons(@PathVariable("id")Long id){
        return followService.followCommons(id);
    }
}
