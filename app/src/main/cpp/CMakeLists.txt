cmake_minimum_required(VERSION 3.22.1)
project(node_bridge)
add_library(node_bridge SHARED node_bridge.cpp)
find_library(log-lib log)
target_link_libraries(node_bridge ${log-lib} dl)

# Node 项目执行器（照手机端）：Android 只打包名为 lib*.so 的原生可执行
# 文件，Gradle staging 把它拷进 generated jniLibs 随包；缺了它项目
# 启动就报缺少 libnode_runner.so。信号桥供停止项目进程组用。
add_executable(node_runner node_project_runner.cpp)
set_target_properties(node_runner PROPERTIES OUTPUT_NAME "libnode_runner.so")
target_link_libraries(node_runner dl)
add_dependencies(node_bridge node_runner)
if (NODE_RUNNER_STAGE)
    add_custom_command(TARGET node_runner POST_BUILD
        COMMAND ${CMAKE_COMMAND} -E make_directory "${NODE_RUNNER_STAGE}/${ANDROID_ABI}"
        COMMAND ${CMAKE_COMMAND} -E copy_if_different "$<TARGET_FILE:node_runner>" "${NODE_RUNNER_STAGE}/${ANDROID_ABI}/libnode_runner.so"
        COMMENT "Staging the Node project executable for Android packaging")
endif()

add_library(node_project_bridge SHARED node_project_bridge.cpp)
