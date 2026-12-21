package com.agito.anime.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

@Data
public class RegisterDTO {
    @NotBlank(message = "用户名不能为空")
    @Size(min = 3, max = 20, message = "用户名长度须为 3~20 位")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(min = 8, max = 20, message = "密码长度须为 8~20 位")
    private String password;

    private String nickname;
    private String phone;
    private String email;

    /** 注册时勾选的兴趣标签 code 列表（冷启动初始画像，12 类多选） */
    @NotNull(message = "请至少选择 3 个兴趣标签")
    @Size(min = 3, message = "请至少选择 3 个兴趣标签")
    private List<String> interestCodes;
}
