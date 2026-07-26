package com.knowledgehub.repository;

import com.knowledgehub.model.DocumentVector;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface DocumentVectorRepository extends JpaRepository<DocumentVector, Long> {
    List<DocumentVector> findByFileMd5OrderByChunkId(String fileMd5);

    default List<DocumentVector> findByFileMd5(String fileMd5) {
        return findByFileMd5OrderByChunkId(fileMd5);
    }

    List<DocumentVector> findByFileMd5AndParentNodeIdOrderByChunkId(
            String fileMd5, String parentNodeId);

    List<DocumentVector> findByFileMd5AndParentNodeIdInOrderByChunkId(
            String fileMd5, List<String> parentNodeIds);

    /**
     * 删除指定文件MD5的所有文档向量记录
     * 
     * @param fileMd5 文件MD5
     */
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM document_vectors WHERE file_md5 = ?1", nativeQuery = true)
    void deleteByFileMd5(String fileMd5);
}
