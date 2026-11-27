package com.example.demo.controller;

import com.example.demo.entity.login;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import org.apache.catalina.User;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.stereotype.Controller;

import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;
import java.util.Scanner;

@Controller
public class UserUI {



    @PostMapping("login")
    public String login(@RequestParam String username,@RequestParam String password){
      /*  System.out.println("拿到前端账号：" + username);
        System.out.println("拿到前端密码：" + password);*/

        login login =new login("admin","123456");
        String name;
        System.out.println("账号："+login.getUsername()+"密码:" + login.getPassword() );
        //判断账号是否存在
        if (username.equals(login.getUsername()) && password.equals(login.getPassword())){
            name="user";
            System.out.println("拿到前端账号：登陆成功"  );
        }else {
            name="";
            System.out.println("拿到前端账号：登陆失败"  );
        }
        //返回给前端数据值
        return name;
    }


}
