# Keep XML-inflated custom views, RootEncoder GL filters, and render error callbacks across R8
-keep class com.babatts.overlay.ui.preview.StreamCompositionView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.babatts.overlay.ui.preview.StageBackdropView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class * extends com.pedro.encoder.input.gl.render.filters.BaseFilterRender { *; }
-keep interface com.pedro.library.view.RenderErrorCallback { *; }
