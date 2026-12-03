# NeuralScale Vulkan FSR layer. GPL-3.0; see UPSTREAM-LICENSE-GPL-3.0.txt.
add_library(VkLayer_winlator_fsr4_npu SHARED
    fsr4_layer.c
    fsr4_pipeline.c
    fsr412_lite.c
    fsr411_full_gpu.c
    fsr3_gpu.c
    sgsr2_gpu.c
    fsr4_qnn.c
)
target_include_directories(VkLayer_winlator_fsr4_npu PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_definitions(VkLayer_winlator_fsr4_npu PRIVATE VK_USE_PLATFORM_ANDROID_KHR=1)
target_compile_options(VkLayer_winlator_fsr4_npu PRIVATE
    -O2 -Wall -Wextra -Wno-unused-function -Wno-missing-field-initializers
    -fvisibility=hidden
)
target_link_libraries(VkLayer_winlator_fsr4_npu PRIVATE android log dl m)

# Compile the FSR 3.1 temporal compute passes and embed SPIR-V into the layer.
set(FSR3_SHADER_SRC ${CMAKE_CURRENT_SOURCE_DIR}/shaders)
set(FSR3_SHADER_OUT ${CMAKE_CURRENT_BINARY_DIR}/generated)
file(MAKE_DIRECTORY ${FSR3_SHADER_OUT})
set(FSR3_SHADER_HEADERS)
foreach(shader IN ITEMS fsr3_prepare fsr3_accumulate fsr3_rcas sgsr2_convert sgsr2_activate sgsr2_upscale)
    set(src ${FSR3_SHADER_SRC}/${shader}.comp)
    set(spv ${FSR3_SHADER_OUT}/${shader}.spv)
    set(hdr ${FSR3_SHADER_OUT}/${shader}.spv.h)
    add_custom_command(
        OUTPUT ${hdr}
        COMMAND "${GLSLC}" --target-env=vulkan1.1 -O "${src}" -o "${spv}"
        COMMAND "${CMAKE_COMMAND}"
            -DINPUT_FILE=${spv}
            -DOUTPUT_FILE=${hdr}
            -DVAR_NAME=${shader}_spv
            -P "${CMAKE_CURRENT_SOURCE_DIR}/../winlator/vk/bin2c.cmake"
        DEPENDS "${src}" "${CMAKE_CURRENT_SOURCE_DIR}/../winlator/vk/bin2c.cmake"
        COMMENT "Compiling embedded NeuralScale FSR3 shader ${shader}"
        VERBATIM
    )
    list(APPEND FSR3_SHADER_HEADERS ${hdr})
endforeach()
add_custom_target(fsr3_embedded_shaders DEPENDS ${FSR3_SHADER_HEADERS})
add_dependencies(VkLayer_winlator_fsr4_npu fsr3_embedded_shaders)
target_include_directories(VkLayer_winlator_fsr4_npu PRIVATE ${FSR3_SHADER_OUT})
