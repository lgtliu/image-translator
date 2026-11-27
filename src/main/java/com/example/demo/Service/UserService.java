package com.example.demo.service;

import org.apache.catalina.User;

import java.util.List;

public interface UserService {
    // 登录方法
    boolean login(String username, String password);
    // 查询全部用户（给表格展示用）
    List<User> findAll();
}
