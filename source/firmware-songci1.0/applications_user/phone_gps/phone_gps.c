#include <furi.h>
#include <gui/gui.h>
#include <input/input.h>
#include <furi_hal_serial.h>
#include <furi_hal_serial_control.h>
#include <string.h>
#include <stdio.h>

#define RX_CAP 192

typedef struct {
    FuriHalSerialHandle* serial;
    volatile uint8_t rx[RX_CAP];
    volatile uint16_t rx_len;
    volatile bool line_ready;
    char line[RX_CAP];
    char lat[22];
    char lon[22];
    char extra[22];
    bool busy;
} PhoneGps;

static void phone_gps_rx(FuriHalSerialHandle* handle, FuriHalSerialRxEvent event, void* context) {
    PhoneGps* app = context;
    if((event & FuriHalSerialRxEventData) == 0) return;
    while(furi_hal_serial_async_rx_available(handle)) {
        uint8_t b = furi_hal_serial_async_rx(handle);
        if(app->line_ready) continue;
        if(b == '\n') {
            uint16_t n = app->rx_len;
            if(n >= RX_CAP) n = RX_CAP - 1;
            for(uint16_t i = 0; i < n; i++) app->line[i] = (char)app->rx[i];
            app->line[n] = 0;
            app->rx_len = 0;
            app->line_ready = true;
        } else if(b != '\r' && app->rx_len + 1 < RX_CAP) {
            app->rx[app->rx_len++] = b;
        }
    }
}

static void phone_gps_ask(PhoneGps* app) {
    if(!app->serial || app->busy) return;
    app->busy = true;
    const char* cmd = "GPS?\n";
    furi_hal_serial_tx(app->serial, (const uint8_t*)cmd, strlen(cmd));
}

static void phone_gps_take_line(PhoneGps* app) {
    if(!app->line_ready) return;
    if(strncmp(app->line, "GPS ", 4) == 0) {
        const char* p = app->line + 4;
        char* dsts[3] = {app->lat, app->lon, app->extra};
        for(int n = 0; n < 3; n++) {
            while(*p == ' ') p++;
            size_t i = 0;
            while(*p && *p != ' ' && i + 1 < 22) dsts[n][i++] = *p++;
            dsts[n][i] = 0;
        }
    } else if(app->line[0]) {
        snprintf(app->extra, sizeof(app->extra), "%.21s", app->line);
    }
    app->line_ready = false;
    app->busy = false;
}

static void phone_gps_draw(Canvas* canvas, void* context) {
    PhoneGps* app = context;
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 12, "Phone GPS");
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, 2, 28, app->lat[0] ? app->lat : "Waiting for fix");
    canvas_draw_str(canvas, 2, 40, app->lon[0] ? app->lon : "OK: refresh");
    canvas_draw_str(canvas, 2, 54, app->extra[0] ? app->extra : "Phone location");
}

static void phone_gps_input(InputEvent* event, void* context) {
    furi_message_queue_put((FuriMessageQueue*)context, event, 0);
}

int32_t phone_gps_app(void* p) {
    UNUSED(p);
    PhoneGps* app = malloc(sizeof(PhoneGps));
    memset(app, 0, sizeof(PhoneGps));

    app->serial = furi_hal_serial_control_acquire(FuriHalSerialIdLpuart);
    if(app->serial) {
        furi_hal_serial_init(app->serial, 115200);
        furi_hal_serial_async_rx_start(app->serial, phone_gps_rx, app, false);
        phone_gps_ask(app);
    } else {
        snprintf(app->extra, sizeof(app->extra), "UART busy");
    }

    FuriMessageQueue* queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    ViewPort* view = view_port_alloc();
    view_port_draw_callback_set(view, phone_gps_draw, app);
    view_port_input_callback_set(view, phone_gps_input, queue);
    Gui* gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(gui, view, GuiLayerFullscreen);

    InputEvent event;
    bool running = true;
    uint8_t ticks = 0;
    while(running) {
        phone_gps_take_line(app);
        if(furi_message_queue_get(queue, &event, 200) == FuriStatusOk &&
           event.type == InputTypeShort) {
            if(event.key == InputKeyBack) running = false;
            else if(event.key == InputKeyOk) phone_gps_ask(app);
        }
        if(++ticks >= 10) {
            ticks = 0;
            phone_gps_ask(app);
        }
        view_port_update(view);
    }

    if(app->serial) {
        furi_hal_serial_async_rx_stop(app->serial);
        furi_hal_serial_deinit(app->serial);
        furi_hal_serial_control_release(app->serial);
    }
    gui_remove_view_port(gui, view);
    furi_record_close(RECORD_GUI);
    view_port_free(view);
    furi_message_queue_free(queue);
    free(app);
    return 0;
}
