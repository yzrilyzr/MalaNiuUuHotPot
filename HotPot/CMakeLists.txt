project ("HotPotVM")


file(GLOB_RECURSE SRC_DIR_LIST "*.h" "*.hpp" "*.cpp")
add_library(${PROJECT_NAME} SHARED ${SRC_DIR_LIST})

target_include_directories(${PROJECT_NAME} PRIVATE
"${CMAKE_SOURCE_DIR}/yzrutil/main"
"${CMAKE_SOURCE_DIR}/FAQ/main"
${PROJECT_SOURCE_DIR}
)

if(MSVC)
    target_compile_options(${PROJECT_NAME} PRIVATE /MD)
    if(CMAKE_BUILD_TYPE STREQUAL "Debug")
        
    else()
        #target_compile_options(${PROJECT_NAME} PRIVATE /O2 /Ob2 /Oi /Ot /GL /jumptablerdata)
        target_compile_options(${PROJECT_NAME} PRIVATE /O2 /Ob2 /Oi /Ot /GL)
        target_link_options(${PROJECT_NAME} PRIVATE /LTCG)
    endif()
else()
    target_compile_options(${PROJECT_NAME} PRIVATE -O3 -flto)
    target_link_options(${PROJECT_NAME} PRIVATE -flto)
endif()

target_precompile_headers(${PROJECT_NAME} PRIVATE hpvm.h)

set_target_properties(${PROJECT_NAME} PROPERTIES OUTPUT_NAME "${PROJECT_NAME}")
set_target_properties(${PROJECT_NAME} PROPERTIES RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")

target_link_libraries(${PROJECT_NAME} PRIVATE yzrutil FAQ)