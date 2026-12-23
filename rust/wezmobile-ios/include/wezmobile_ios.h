#ifndef WEZMOBILE_IOS_H
#define WEZMOBILE_IOS_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Returns a heap-allocated UTF-8 string describing the linked Rust core
 * version, upstream WezTerm revision, and initial runtime zoom percentage.
 * Caller must release the returned pointer with `wezmobile_ios_free_string`.
 */
char *wezmobile_ios_version(void);

/**
 * Frees a string previously returned by any `wezmobile_ios_*` function.
 * Passing NULL is a safe no-op.
 */
void wezmobile_ios_free_string(char *ptr);

/* --- Surface / Render / Viewport / Input (26) --- */
bool wezmobile_ios_surface_created(void *ui_view, int32_t width, int32_t height, int32_t density_dpi);
bool wezmobile_ios_surface_changed(int32_t width, int32_t height);
void wezmobile_ios_surface_redraw_needed(void);
void wezmobile_ios_surface_destroyed(void);
char *wezmobile_ios_sync_remote_pty_size(void);
void wezmobile_ios_set_ime_overlay_inset(int32_t inset_px);
char *wezmobile_ios_set_terminal_zoom(int32_t zoom_percent);
int32_t wezmobile_ios_scroll_by_rows(int32_t delta_rows);
int32_t wezmobile_ios_scroll_for_selection(int32_t delta_rows);
int32_t wezmobile_ios_scroll_to_bottom(void);
int32_t wezmobile_ios_selection_input_context(float x, float y);
bool wezmobile_ios_selection_start_input_box(float x, float y);
bool wezmobile_ios_selection_start(float x, float y);
bool wezmobile_ios_selection_update(float x, float y);
bool wezmobile_ios_selection_select_all(void);
void wezmobile_ios_selection_clear(void);
char *wezmobile_ios_selection_text(void);
char *wezmobile_ios_selection_raw_text(void);
int32_t wezmobile_ios_selection_update_handle(bool is_start, float x, float y);
bool wezmobile_ios_selection_bounds(float *out_bounds);
char *wezmobile_ios_selection_detect_link(void);
bool wezmobile_ios_selection_expand_to_link(void);
char *wezmobile_ios_begin_viewport_export(void);
char *wezmobile_ios_viewport_export_wait(void);
void wezmobile_ios_key_event(int32_t key_code, int32_t unicode_code_point, int32_t meta_state, bool is_down);
bool wezmobile_ios_remote_mouse_wheel(float x, float y, int32_t delta);

/* --- SSH (11) --- */
char *wezmobile_ios_ssh_start(
    const char *host,
    const char *user,
    int32_t port,
    const char *app_files_dir,
    const char *identity_file,
    const char *transport_json
);
bool wezmobile_ios_ssh_has_session(void);
char *wezmobile_ios_ssh_open_pty(void);
bool wezmobile_ios_ssh_pty_ready(void);
char *wezmobile_ios_ssh_write_text(const char *text);
bool wezmobile_ios_ssh_pump_terminal(void);
char *wezmobile_ios_ssh_disconnect(void);
char *wezmobile_ios_ssh_poll_event(void);
char *wezmobile_ios_ssh_pending_event(void);
char *wezmobile_ios_ssh_answer_host_verification(bool trust);
char *wezmobile_ios_ssh_answer_authentication(const char *answers_json);

/* --- SSHMUX (15) --- */
char *wezmobile_ios_mux_start(
    const char *host,
    const char *user,
    int32_t port,
    const char *app_files_dir,
    const char *identity_file,
    const char *remote_wezterm_path,
    int64_t preferred_remote_tab_id,
    const char *transport_json
);
bool wezmobile_ios_mux_has_session(void);
bool wezmobile_ios_mux_ready(void);
bool wezmobile_ios_mux_pump_terminal(void);
char *wezmobile_ios_mux_poll_event(void);
char *wezmobile_ios_mux_pending_event(void);
char *wezmobile_ios_mux_answer_host_verification(bool trust);
char *wezmobile_ios_mux_answer_authentication(const char *answers_json);
char *wezmobile_ios_mux_current_tabs(void);
char *wezmobile_ios_mux_activate_relative(int32_t delta);
char *wezmobile_ios_mux_activate_tab(int64_t remote_tab_id);
char *wezmobile_ios_mux_spawn_tab(void);
char *wezmobile_ios_mux_close_active_tab(void);
char *wezmobile_ios_mux_detach(void);
bool wezmobile_ios_mux_ping(void);

#ifdef __cplusplus
}
#endif

#endif /* WEZMOBILE_IOS_H */
