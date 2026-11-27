package com.example.demo.service;

import com.example.demo.model.TranslationOutcome;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 降级翻译实现：内置一份常用词条词典，不依赖任何外部服务。
 *
 * <p><b>定位：</b>这是一个「兜底」而非正式的翻译引擎。当本地模型网关未启动、
 * 网络不通或模型返回格式异常时，{@link SmartTranslationService} 会退到这里，
 * 保证网站始终能走通完整的「识别 → 翻译 → 回写」链路，方便演示和离线使用。</p>
 *
 * <p>它只能命中词典里收录的词（主要是界面按钮、标识牌等常见文案），
 * 未收录的原文会原样保留。因此返回的 engine 标识为 {@code demo-dictionary}，
 * 前端会据此提示用户「翻译可能不完整」。</p>
 */
@Service
public class DemoDictionaryTranslationService {

    /** 英译中词典；在 {@link #buildDictionary()} 中按词长降序排好，保证长短语优先匹配。 */
    private static final Map<String, String> EN_ZH = buildDictionary();

    /**
     * 用内置词典翻译每一行文本。
     *
     * <p>目标语言以 {@code zh} 开头（如 zh-CN）时走英译中，否则走中译英。
     * 词典是双向复用的：中译英直接把映射反过来用即可，无需维护第二份表。</p>
     *
     * @param texts      原文行列表
     * @param sourceLang 源语言代码（本实现未使用，仅保留接口一致性）
     * @param targetLang 目标语言代码，用于决定翻译方向
     * @return 译文列表 + 引擎标识 {@code demo-dictionary}
     */
    public TranslationOutcome translate(List<String> texts, String sourceLang, String targetLang) {
        boolean toChinese = targetLang != null && targetLang.toLowerCase().startsWith("zh");
        List<String> result = new ArrayList<>();
        for (String text : texts) {
            result.add(toChinese ? enToZh(text) : zhToEn(text));
        }
        return new TranslationOutcome(result, "demo-dictionary");
    }

    /**
     * 英译中：逐条替换词典中出现的英文词/短语。
     *
     * <p>用正则的 {@code \b} 单词边界，避免把 "open" 误匹配到 "opening" 里；
     * {@code (?i)} 开启忽略大小写，因此 "EXIT"、"Exit"、"exit" 都能命中。
     * {@code Pattern.quote()} 把 key 中的空格等字符按字面量处理。</p>
     *
     * @param text 原始英文文本
     * @return 替换后的文本（未收录的词保持原样）
     */
    private String enToZh(String text) {
        String result = text;
        for (Map.Entry<String, String> entry : EN_ZH.entrySet()) {
            Pattern pattern = Pattern.compile("(?i)\\b" + Pattern.quote(entry.getKey()) + "\\b");
            result = pattern.matcher(result).replaceAll(entry.getValue());
        }
        return result;
    }

    /**
     * 中译英：把文本中出现的中文词条替换回英文。
     *
     * <p>中文没有单词边界，因此这里用简单的字符串替换即可，
     * 同样依赖「长词优先」的排序来避免短词先被替换掉。</p>
     *
     * @param text 原始中文文本
     * @return 替换后的文本
     */
    private String zhToEn(String text) {
        String result = text;
        for (Map.Entry<String, String> entry : EN_ZH.entrySet()) {
            result = result.replace(entry.getValue(), entry.getKey());
        }
        return result;
    }

    /**
     * 构建并初始化词典。
     *
     * <p>词条主要覆盖两类图片翻译的高频场景：软件界面文案（登录、保存、设置等）
     * 和公共场所标识（出口、洗手间、禁止停车等）。</p>
     *
     * <p><b>为什么要按 key 长度降序排序：</b>词典里同时存在
     * {@code "sign in" → 登录} 和 {@code "in" → ...} 这类包含关系时，
     * 若短词先匹配，长短语就会被拆散。排序后逐个替换可保证最长的短语优先生效。</p>
     *
     * @return 按 key 长度降序排列的不可变语义词典（LinkedHashMap 保持插入顺序）
     */
    private static Map<String, String> buildDictionary() {
        Map<String, String> raw = new LinkedHashMap<>();
        // 常见界面 / 标识文案
        raw.put("welcome", "欢迎");
        raw.put("hello", "你好");
        raw.put("goodbye", "再见");
        raw.put("exit", "出口");
        raw.put("entrance", "入口");
        raw.put("open", "营业中");
        raw.put("closed", "已关闭");
        raw.put("close", "关闭");
        raw.put("menu", "菜单");
        raw.put("price", "价格");
        raw.put("free", "免费");
        raw.put("sale", "促销");
        raw.put("discount", "折扣");
        raw.put("new", "新品");
        raw.put("hot", "热门");
        raw.put("popular", "热门");
        raw.put("search", "搜索");
        raw.put("settings", "设置");
        raw.put("language", "语言");
        raw.put("download", "下载");
        raw.put("upload", "上传");
        raw.put("save", "保存");
        raw.put("delete", "删除");
        raw.put("edit", "编辑");
        raw.put("submit", "提交");
        raw.put("cancel", "取消");
        raw.put("confirm", "确认");
        raw.put("login", "登录");
        raw.put("logout", "退出登录");
        raw.put("sign in", "登录");
        raw.put("register", "注册");
        raw.put("password", "密码");
        raw.put("username", "用户名");
        raw.put("email", "邮箱");
        raw.put("user", "用户");
        raw.put("account", "账户");
        raw.put("profile", "个人资料");
        raw.put("home", "首页");
        raw.put("back", "返回");
        raw.put("next", "下一步");
        raw.put("previous", "上一步");
        raw.put("continue", "继续");
        raw.put("start", "开始");
        raw.put("stop", "停止");
        raw.put("pause", "暂停");
        raw.put("play", "播放");
        raw.put("error", "错误");
        raw.put("warning", "警告");
        raw.put("success", "成功");
        raw.put("failed", "失败");
        raw.put("loading", "加载中");
        raw.put("please wait", "请稍候");
        raw.put("thank you", "谢谢");
        raw.put("thanks", "谢谢");
        raw.put("no parking", "禁止停车");
        raw.put("restroom", "洗手间");
        raw.put("toilet", "洗手间");
        raw.put("emergency", "紧急");
        raw.put("danger", "危险");
        raw.put("caution", "注意");
        raw.put("help", "帮助");
        raw.put("support", "支持");
        raw.put("contact", "联系");
        raw.put("about", "关于");
        raw.put("copyright", "版权所有");
        raw.put("all rights reserved", "版权所有");
        raw.put("terms of use", "使用条款");
        raw.put("privacy policy", "隐私政策");
        raw.put("add to cart", "加入购物车");
        raw.put("checkout", "结账");
        raw.put("order", "订单");
        raw.put("payment", "支付");
        raw.put("shipping", "配送");
        raw.put("delivery", "配送");
        raw.put("customer service", "客户服务");
        raw.put("office", "办公室");
        raw.put("reception", "前台");
        raw.put("elevator", "电梯");
        raw.put("stairs", "楼梯");
        raw.put("wifi", "无线网络");
        raw.put("airport", "机场");
        raw.put("station", "车站");
        raw.put("hotel", "酒店");
        raw.put("restaurant", "餐厅");
        raw.put("hospital", "医院");
        raw.put("school", "学校");
        raw.put("bank", "银行");
        raw.put("today", "今日");
        raw.put("tomorrow", "明日");
        raw.put("now", "现在");
        raw.put("time", "时间");
        raw.put("date", "日期");

        /* 为含空格的短语补充「去空格别名」：
         * PP-OCR 的识别结果常把英文短语里的空格丢掉（如 NO PARKING -> NOPARKING、
         * 出口 EXIT -> 出口EXIT），若不处理，词典里的带空格 key 就匹配不上。
         * 这里额外注册无空格版本指向同一个译文，长度依然降序，保证长短语优先。 */
        Map<String, String> expanded = new LinkedHashMap<>(raw);
        for (Map.Entry<String, String> entry : new LinkedHashMap<>(raw).entrySet()) {
            if (entry.getKey().contains(" ")) {
                expanded.putIfAbsent(entry.getKey().replace(" ", ""), entry.getValue());
            }
        }

        // 长词优先，避免 "sign in" 被 "in" 之类规则干扰
        Map<String, String> sorted = new LinkedHashMap<>();
        expanded.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<String, String> e) -> e.getKey().length()).reversed())
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }
}
