package com.example.demo.entity;

public class login {
  //账号
    public   String username;
    //密码
      public  String password;

  public login(String username, String password) {
   this.setPassword(username);
   this.setPassword(password);
  }

  public void setPassword(String password) {
    this.password = password;
  }

  public void setUsername(String username) {
    this.username = username;
  }

  public String getUsername() {
    return username;
  }

  public String getPassword() {
    return password;
  }

 /* public  void   getlogin(String username, String password){
//return username+" "+password;
  }*/
  @Override
  public String toString() {
    return super.toString();
  }
}
