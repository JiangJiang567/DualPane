# 这是精简版 Makefile，够编出 .3dsx。
# 如果你的 devkitPro 版本较新、或这里报错，直接用官方模板覆盖：
#   cp -r $DEVKITPRO/templates/3ds/.  .
# 然后把 source/template.c 删掉，只留我们的 source/main.c，并改 TARGET / APP_TITLE。

ifeq ($(strip $(DEVKITARM)),)
$(error "请先设置 DEVKITARM，例如 export DEVKITARM=$DEVKITPRO/devkitARM")
endif

include $(DEVKITARM)/3ds_rules

TARGET   := dp3dsprobe
BUILD    := build
SOURCES  := source
INCLUDES := include

ARCH := -march=armv6k -mtune=mpcore -mfloat-abi=hard -mtp=soft

CFLAGS  := -g -O2 -Wall -ffunction-sections -fdata-sections
CFLAGS  += -D__3DS__ -DARM11 -D_3DS
CFLAGS  += $(foreach d,$(INCLUDES),-I$(CURDIR)/$(d))
CFLAGS  += -I$(DEVKITPRO)/libctru/include

LDFLAGS := -specs=3dsx.specs -g $(ARCH) -Wl,-Map,$(TARGET).map
LIBS    := -lctru -lm

SRC := $(wildcard $(SOURCES)/*.c)
OBJ := $(patsubst $(SOURCES)/%.c,$(BUILD)/%.o,$(SRC))

.PHONY: all clean

all: $(TARGET).3dsx

$(BUILD):
	@mkdir -p $@

$(BUILD)/%.o: $(SOURCES)/%.c | $(BUILD)
	$(CC) $(CFLAGS) $(ARCH) -c $< -o $@

$(TARGET).elf: $(OBJ)
	$(CC) $(LDFLAGS) $(ARCH) $^ -L$(DEVKITPRO)/libctru/lib $(LIBS) -o $@

$(TARGET).3dsx: $(TARGET).elf
	3dsxtool $< $@

clean:
	rm -rf $(BUILD) $(TARGET).elf $(TARGET).3dsx $(TARGET).map
