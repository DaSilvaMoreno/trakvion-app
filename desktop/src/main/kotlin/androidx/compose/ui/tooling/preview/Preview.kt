package androidx.compose.ui.tooling.preview

/** As prévias do Android Studio não existem no build Windows: a anotação só precisa compilar. */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.ANNOTATION_CLASS)
@Repeatable
annotation class Preview(
    val name: String = "",
    val group: String = "",
    val widthDp: Int = -1,
    val heightDp: Int = -1,
    val showBackground: Boolean = false,
    val backgroundColor: Long = 0,
)
