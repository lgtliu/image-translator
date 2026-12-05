package com.example.demo.controller;

import com.example.demo.edit.EditableBlock;
import com.example.demo.edit.EditRenderService;
import com.example.demo.edit.EditSessionStore;
import com.example.demo.exception.ApiException;
import com.example.demo.model.EditBlockPatch;
import com.example.demo.model.EditInfo;
import com.example.demo.model.EditRenderRequest;
import com.example.demo.model.EditRenderResponse;
import com.example.demo.service.ResultImageStore;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 译文可编辑接口。
 *
 * <p>翻译接口返回的图不再是"烧死"的像素：它同时带一份可编辑会话
 * （擦除后的底图 + 带坐标的文本块）。用户在页面上改词、改字号，
 * 前端把补丁提交到这里，服务端在底图上整体重绘并返回新图地址。</p>
 *
 * <p>三个接口：</p>
 * <ul>
 *   <li>{@code GET  /api/edits/{editId}}          —— 取会话快照（底图地址 + 文本块）；</li>
 *   <li>{@code GET  /api/edits/{editId}/base}     —— 取擦除后的底图；</li>
 *   <li>{@code POST /api/edits/{editId}/render}   —— 提交修改并重绘，返回新图。</li>
 * </ul>
 */
@RestController
public class EditController {

    /** 可编辑会话仓库（底图 PNG + 文本块）。 */
    private final EditSessionStore sessions;
    /** 重绘服务：在底图上按文本块重新排版绘制。 */
    private final EditRenderService editRenderService;
    /** 结果图仓库：重绘产物入库存，响应只带地址。 */
    private final ResultImageStore resultImageStore;

    public EditController(EditSessionStore sessions,
                          EditRenderService editRenderService,
                          ResultImageStore resultImageStore) {
        this.sessions = sessions;
        this.editRenderService = editRenderService;
        this.resultImageStore = resultImageStore;
    }

    /**
     * 取可编辑会话快照。
     *
     * @param editId 会话 id
     * @return 底图地址、图片尺寸、目标语言与全部文本块
     */
    @GetMapping("/api/edits/{editId}")
    public EditInfo info(@PathVariable String editId) {
        EditSessionStore.Session session = sessions.get(editId);
        return new EditInfo(session.id(), "/api/edits/" + session.id() + "/base",
                session.width(), session.height(), session.targetLang(), session.blocks());
    }

    /**
     * 取擦除后的底图（原文已擦除、译文未绘制）。
     *
     * @param editId 会话 id
     * @return PNG 字节流
     */
    @GetMapping("/api/edits/{editId}/base")
    public ResponseEntity<byte[]> base(@PathVariable String editId) {
        byte[] png = sessions.get(editId).basePng();
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=1800")
                .body(png);
    }

    /**
     * 提交修改并重绘。
     *
     * <p>每次重绘都从底图开始，不在上一版结果上叠加：同一块改动两次不会变粗，
     * 改回原文也等于撤销。</p>
     *
     * @param editId  会话 id
     * @param request 补丁列表（只含要改的块；空列表表示按现有块原样重绘）
     * @return 新图地址与回写实际字号后的文本块
     */
    @PostMapping("/api/edits/{editId}/render")
    public EditRenderResponse render(@PathVariable String editId,
                                     @RequestBody EditRenderRequest request) {
        EditSessionStore.Session session = sessions.get(editId);
        BufferedImage baseImage;
        try {
            baseImage = ImageIO.read(new ByteArrayInputStream(session.basePng()));
        } catch (IOException e) {
            throw new ApiException("底图解码失败: " + e.getMessage(), e);
        }
        if (baseImage == null) {
            throw new ApiException("底图解码失败：图片格式无法识别", 422);
        }

        List<EditableBlock> merged = applyPatches(session.blocks(), request.blocks(),
                session.width(), session.height());
        EditRenderService.Result result =
                editRenderService.render(baseImage, merged, session.targetLang());

        byte[] png;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(result.image(), "png", out);
            png = out.toByteArray();
        } catch (IOException e) {
            throw new ApiException("生成结果图片失败: " + e.getMessage(), e);
        }
        String url = resultImageStore.url(resultImageStore.put(png));
        sessions.updateBlocks(editId, result.blocks());
        return new EditRenderResponse(url, result.blocks());
    }

    /**
     * 合并补丁：按块 id 匹配，未匹配的补丁忽略（会话可能已过期重建）。
     * 改词、改字号、改位置（拖拽）都在同一个补丁里；坐标越界时钳制回图内。
     *
     * @param blocks  当前块
     * @param patches 用户提交的补丁
     * @param imgW    图片宽度（坐标钳制用）
     * @param imgH    图片高度
     * @return 修改后的块（顺序与当前块一致）
     */
    private List<EditableBlock> applyPatches(List<EditableBlock> blocks, List<EditBlockPatch> patches,
                                             int imgW, int imgH) {
        Map<String, EditBlockPatch> byId = new HashMap<>();
        for (EditBlockPatch patch : patches) {
            if (patch != null && patch.id() != null) {
                byId.put(patch.id(), patch);
            }
        }
        List<EditableBlock> merged = new ArrayList<>(blocks.size());
        for (EditableBlock block : blocks) {
            EditBlockPatch patch = byId.get(block.id());
            merged.add(patch == null ? block
                    : block.patch(patch.text(), patch.fontSize(), patch.visible(),
                                  patch.x(), patch.y(), patch.width(), patch.height(),
                                  patch.colorRgb(), patch.align(), patch.rotation())
                           .clampedTo(imgW, imgH));
        }
        return merged;
    }
}
