package com.loom.agent.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.agent.model.Attachment;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code attachments} 表的 MyBatis-Plus Mapper。
 *
 * <p>查询全部写在 {@code AttachmentService} 里（与 {@code MessageMapper} /
 * {@code SessionMapper} 的做法一致）：这里只声明"它是 BaseMapper"。
 */
@Mapper
public interface AttachmentMapper extends BaseMapper<Attachment> {
}
