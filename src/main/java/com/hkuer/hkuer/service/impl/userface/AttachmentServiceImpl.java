package com.hkuer.hkuer.service.impl.userface;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hkuer.hkuer.entity.PO.Attachment;
import com.hkuer.hkuer.mapper.userface.AttachmentMapper;
import com.hkuer.hkuer.service.userface.AttachmentService;
import com.hkuer.hkuer.service.userface.OssService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 附件生命周期管理服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttachmentServiceImpl implements AttachmentService {

    private final AttachmentMapper attachmentMapper;
    private final OssService ossService;

    @Override
    public void savePending(String url) {
        Attachment attachment = new Attachment();
        attachment.setUrl(url);
        attachment.setStatus(0); // PENDING
        attachment.setCreateTime(LocalDateTime.now().withNano(0));
        attachmentMapper.insert(attachment);
    }

    @Override
    @Transactional
    public void activateByUrls(List<String> urls) {
        if (urls == null || urls.isEmpty()) {
            return;
        }
        // 批量将匹配的 URL 记录更新为 ACTIVE(1)
        attachmentMapper.update(null,
                new LambdaUpdateWrapper<Attachment>()
                        .set(Attachment::getStatus, 1)
                        .eq(Attachment::getStatus, 0)
                        .in(Attachment::getUrl, urls));
    }

    @Override
    public int cleanAllPending() {
        // 仅清理超过 24 小时的临时附件，避免误删正在编辑中的上传，且不在数据库事务内执行 OSS 网络调用
        LocalDateTime cutoff = LocalDateTime.now().minusHours(24);
        List<Attachment> pendingList = attachmentMapper.selectList(
                new LambdaQueryWrapper<Attachment>()
                        .eq(Attachment::getStatus, 0)
                        .lt(Attachment::getCreateTime, cutoff)
                        .last("LIMIT 500"));

        if (pendingList.isEmpty()) {
            return 0;
        }

        int cleaned = 0;
        for (Attachment att : pendingList) {
            // 先按 status=0 CAS 删库；若已被并发激活为 status=1，则跳过 OSS 删除
            int deleted = attachmentMapper.delete(new LambdaQueryWrapper<Attachment>()
                    .eq(Attachment::getId, att.getId())
                    .eq(Attachment::getStatus, 0));
            if (deleted != 1) {
                continue;
            }
            cleaned++;
            try {
                ossService.deleteFile(att.getUrl());
                log.info("清理临时 OSS 文件: {}", att.getUrl());
            } catch (Exception e) {
                log.warn("删除 OSS 文件失败, url={}, error={}", att.getUrl(), e.getMessage());
            }
        }

        return cleaned;
    }
}
