# DualPane: vendor 里缺了 melonDS 顶层的 cmake/MakeEmbed.cmake，这里补一份等价实现。
# 作用：把 OpenGL_shaders/*.glsl 的内容嵌成 C++ 字符串常量，头文件里出现
#   const char* k<ShaderName> = R"SHADER( ... )SHADER";
# 供 GPU_OpenGL.cpp / GPU3D_OpenGL.cpp 直接编译进去（Android 上不读文件系统）。
#
# 调用方式（melonds_src/OpenGL_shaders/CMakeLists.txt）：
#   cmake -D INPUT_FILE=xxx.glsl -D OUTPUT_FILE=xxx.h -D VAR_NAME=xxx -P MakeEmbed.cmake

if(NOT DEFINED INPUT_FILE OR NOT DEFINED OUTPUT_FILE OR NOT DEFINED VAR_NAME)
    message(FATAL_ERROR "MakeEmbed.cmake: 需要 INPUT_FILE / OUTPUT_FILE / VAR_NAME")
endif()

file(READ "${INPUT_FILE}" CONTENT)

set(HEADER "// 自动生成，勿改：${VAR_NAME}.glsl\nconst char* k${VAR_NAME} =\nR\"SHADER(\n${CONTENT}\n)SHADER\";\n")

file(WRITE "${OUTPUT_FILE}" "${HEADER}")
