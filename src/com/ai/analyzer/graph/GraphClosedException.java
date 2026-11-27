package com.ai.analyzer.graph;

/**
 * 资产图谱实例已关闭（项目被删除、工作区切换或插件卸载）。之后的操作不会重开库，也不会重建目录。
 */
public class GraphClosedException extends IllegalStateException {
    public GraphClosedException(String message) {
        super(message);
    }
}
