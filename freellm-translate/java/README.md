# freellm-translate — 免费大模型 API 翻译工具 (Java)

数据源目录: https://github.com/open-free-llm-api/awesome-freellm-apis
当前使用: 智谱 Z AI（glm-4-flash 长期免费，国内直连）

## 编译与运行

需要 JDK 15+（推荐 JDK 17/21+，已在 JDK 27 上测试通过）。零第三方依赖，纯 JDK。

```bash
javac -encoding UTF-8 Translate.java
set ZAI_API_KEY=你的Key        # Windows
export ZAI_API_KEY=你的Key     # Linux/macOS
set FREE_LLM_API_KEY=你的Key   # 可选通用兜底：未设置提供商专属 Key 时对任意提供商生效
```

## 用法

```bash
java Translate "Hello, world!"                  # 英->中（自动检测方向）
java Translate "你好世界" -t en                  # 中->英
java Translate "Hello" --lang "英语 -> 日语"     # 自定义语言对
java Translate -f article.txt -o out.txt        # 翻译整个文件
java Translate --list                           # 列出所有支持的免费提供商
```

可选参数: `-p 提供商`（zai/groq/llm7/gemini/openrouter/mistral）、`-m 模型ID`、`-k Key`、`-s 源语言`。

## 切换其他免费提供商

用 `-p` 参数 + 对应环境变量即可，例如 Groq:
`export GROQ_API_KEY=xxx && java Translate "Hello" -p groq`
