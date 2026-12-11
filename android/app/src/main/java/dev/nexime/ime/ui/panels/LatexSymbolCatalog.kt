package dev.nexime.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalResources

enum class LatexCategory(@StringRes val labelRes: Int) {
    COMMON(R.string.keyboard_common),
    GREEK(R.string.keyboard_greek),
    OPERATORS(R.string.keyboard_operators),
    STRUCTURES(R.string.keyboard_structures),
    CALCULUS(R.string.keyboard_calculus),
    RECENT(R.string.keyboard_recent)
}

enum class LatexMathShiftState {
    OFF,
    ONCE,
    CAPS_LOCK
}

@Immutable
data class LatexPanelCallbacks(
    val onKeyHaptic: (KeyHapticKind) -> Unit = {},
    val onClosePanel: () -> Unit = {},
    val onCommitLatexSnippet: (beforeCursor: String, afterCursor: String, snippetId: String) -> Unit = { _, _, _ -> },
    val onCommitSymbolText: (String) -> Unit = {},
    val onCursorMove: (Int) -> Unit = {},
    val onSpaceTap: () -> Unit = {},
    val onBackspaceTap: () -> Unit = {},
    val onEnterTap: () -> Unit = {},
    val onCommitLatexLiteral: (String) -> Unit = { sym -> onCommitLatexSnippet(sym, "", "") },
    val onLatexSmartTabJump: () -> Unit = { onCursorMove(1) }
) {
    companion object {
        fun fromKeyboardCallbacks(
            callbacks: NeximeKeyboardCallbacks,
            onCommitLatexLiteral: ((String) -> Unit)? = null,
            onLatexSmartTabJump: (() -> Unit)? = null
        ): LatexPanelCallbacks = LatexPanelCallbacks(
            onKeyHaptic = callbacks::onKeyHaptic,
            onClosePanel = { callbacks.onSetOverlayPanel(NeximeOverlayPanel.NONE) },
            onCommitLatexSnippet = callbacks::onCommitLatexSnippet,
            onCommitSymbolText = callbacks::onCommitSymbolText,
            onCursorMove = callbacks::onSpaceCursorMove,
            onSpaceTap = callbacks::onSpaceTap,
            onBackspaceTap = callbacks::onBackspaceTap,
            onEnterTap = callbacks::onEnterTap,
            onCommitLatexLiteral = onCommitLatexLiteral ?: { sym -> callbacks.onCommitLatexSnippet(sym, "", "") },
            onLatexSmartTabJump = onLatexSmartTabJump ?: { callbacks.onSpaceCursorMove(1) }
        )
    }
}

@Immutable
data class LatexSnippet(
    val id: String,
    val display: String,
    val hint: String,
    val beforeCursor: String,
    val afterCursor: String = "",
    val category: LatexCategory,
    @StringRes val hintRes: Int? = null
)

object LatexCatalog {

    private val commonSnippets: List<LatexSnippet> = listOf(
        LatexSnippet("common_frac", "a/b", "\\frac", "\\frac{", "}{}", LatexCategory.COMMON),
        LatexSnippet("common_sup", "xⁿ", "^{}", "^{", "}", LatexCategory.COMMON),
        LatexSnippet("common_sub", "xₙ", "_{}", "_{", "}", LatexCategory.COMMON),
        LatexSnippet("common_sqrt", "√x", "\\sqrt", "\\sqrt{", "}", LatexCategory.COMMON),
        LatexSnippet("common_sum", "∑", "\\sum", "\\sum_{", "}^{}", LatexCategory.COMMON),
        LatexSnippet("common_int", "∫", "\\int", "\\int_{", "}^{}", LatexCategory.COMMON),
        LatexSnippet("common_lim", "lim", "\\lim", "\\lim_{", "}", LatexCategory.COMMON),
        LatexSnippet("common_infty", "∞", "\\infty", "\\infty", "", LatexCategory.COMMON),
        LatexSnippet("common_pm", "±", "\\pm", "\\pm", "", LatexCategory.COMMON),
        LatexSnippet("common_times", "×", "\\times", "\\times", "", LatexCategory.COMMON),
        LatexSnippet("common_cdot", "·", "\\cdot", "\\cdot", "", LatexCategory.COMMON),
        LatexSnippet("common_div", "÷", "\\div", "\\div", "", LatexCategory.COMMON),
        LatexSnippet("common_neq", "≠", "\\neq", "\\neq", "", LatexCategory.COMMON),
        LatexSnippet("common_leq", "≤", "\\leq", "\\leq", "", LatexCategory.COMMON),
        LatexSnippet("common_geq", "≥", "\\geq", "\\geq", "", LatexCategory.COMMON),
        LatexSnippet("common_approx", "≈", "\\approx", "\\approx", "", LatexCategory.COMMON),
        LatexSnippet("common_to", "→", "\\to", "\\to", "", LatexCategory.COMMON),
        LatexSnippet("common_Rightarrow", "⇒", "\\Rightarrow", "\\Rightarrow", "", LatexCategory.COMMON),
        LatexSnippet("common_Leftrightarrow", "⇔", "\\Leftrightarrow", "\\Leftrightarrow", "", LatexCategory.COMMON),
        LatexSnippet("common_partial", "∂", "\\partial", "\\partial", "", LatexCategory.COMMON),
        LatexSnippet("common_nabla", "∇", "\\nabla", "\\nabla", "", LatexCategory.COMMON),
        LatexSnippet("common_inline_math", "\$·\$", "", "\$", "\$", LatexCategory.COMMON, hintRes = R.string.keyboard_inline_math),
        LatexSnippet("common_display_math", "\$\$", "", "\$\$\n", "\n\$\$", LatexCategory.COMMON, hintRes = R.string.keyboard_display_math),
        LatexSnippet("common_lr_paren", "(·)", "\\left(", "\\left(", "\\right)", LatexCategory.COMMON),
        LatexSnippet("common_parens", "()", "", "(", ")", LatexCategory.COMMON, hintRes = R.string.keyboard_parentheses),
        LatexSnippet("common_brackets", "[x]", "", "[", "]", LatexCategory.COMMON, hintRes = R.string.keyboard_square_brackets),
        LatexSnippet("common_text", "Aa", "\\text", "\\text{", "}", LatexCategory.COMMON),
        LatexSnippet("common_mathbf", "𝐁", "\\mathbf", "\\mathbf{", "}", LatexCategory.COMMON),
        LatexSnippet("common_lt", "<", "", "<", "", LatexCategory.COMMON, hintRes = R.string.keyboard_less_than),
        LatexSnippet("common_gt", ">", "", ">", "", LatexCategory.COMMON, hintRes = R.string.keyboard_greater_than),
        LatexSnippet("common_dot", ".", "", ".", "", LatexCategory.COMMON, hintRes = R.string.keyboard_decimal_point),
        LatexSnippet("common_prime", "'", "", "'", "", LatexCategory.COMMON, hintRes = R.string.keyboard_derivative_prime),
        LatexSnippet("common_fact", "!", "", "!", "", LatexCategory.COMMON, hintRes = R.string.keyboard_factorial),
        LatexSnippet("common_slash", "/", "", "/", "", LatexCategory.COMMON, hintRes = R.string.keyboard_slash),
        LatexSnippet("common_star", "*", "", "*", "", LatexCategory.COMMON, hintRes = R.string.keyboard_asterisk),
        LatexSnippet("common_pipe", "|", "", "|", "", LatexCategory.COMMON, hintRes = R.string.keyboard_vertical_bar),
        LatexSnippet("common_mid", "∣", "\\mid", "\\mid ", "", LatexCategory.COMMON),
        LatexSnippet("common_col_sep", "&", "", "& ", "", LatexCategory.COMMON, hintRes = R.string.keyboard_column_separator),
        LatexSnippet("common_row_break", "\\\\", "", "\\\\ ", "", LatexCategory.COMMON, hintRes = R.string.keyboard_math_line_break)
    )

    private val greekSnippets: List<LatexSnippet> = listOf(
        LatexSnippet("greek_alpha", "α", "\\alpha", "\\alpha", "", LatexCategory.GREEK),
        LatexSnippet("greek_beta", "β", "\\beta", "\\beta", "", LatexCategory.GREEK),
        LatexSnippet("greek_gamma", "γ", "\\gamma", "\\gamma", "", LatexCategory.GREEK),
        LatexSnippet("greek_delta", "δ", "\\delta", "\\delta", "", LatexCategory.GREEK),
        LatexSnippet("greek_epsilon", "ϵ", "\\epsilon", "\\epsilon", "", LatexCategory.GREEK),
        LatexSnippet("greek_varepsilon", "ε", "\\varepsilon", "\\varepsilon", "", LatexCategory.GREEK),
        LatexSnippet("greek_zeta", "ζ", "\\zeta", "\\zeta", "", LatexCategory.GREEK),
        LatexSnippet("greek_eta", "η", "\\eta", "\\eta", "", LatexCategory.GREEK),
        LatexSnippet("greek_theta", "θ", "\\theta", "\\theta", "", LatexCategory.GREEK),
        LatexSnippet("greek_vartheta", "ϑ", "\\vartheta", "\\vartheta", "", LatexCategory.GREEK),
        LatexSnippet("greek_iota", "ι", "\\iota", "\\iota", "", LatexCategory.GREEK),
        LatexSnippet("greek_kappa", "κ", "\\kappa", "\\kappa", "", LatexCategory.GREEK),
        LatexSnippet("greek_lambda", "λ", "\\lambda", "\\lambda", "", LatexCategory.GREEK),
        LatexSnippet("greek_mu", "μ", "\\mu", "\\mu", "", LatexCategory.GREEK),
        LatexSnippet("greek_nu", "ν", "\\nu", "\\nu", "", LatexCategory.GREEK),
        LatexSnippet("greek_xi", "ξ", "\\xi", "\\xi", "", LatexCategory.GREEK),
        LatexSnippet("greek_pi", "π", "\\pi", "\\pi", "", LatexCategory.GREEK),
        LatexSnippet("greek_rho", "ρ", "\\rho", "\\rho", "", LatexCategory.GREEK),
        LatexSnippet("greek_sigma", "σ", "\\sigma", "\\sigma", "", LatexCategory.GREEK),
        LatexSnippet("greek_tau", "τ", "\\tau", "\\tau", "", LatexCategory.GREEK),
        LatexSnippet("greek_upsilon", "υ", "\\upsilon", "\\upsilon", "", LatexCategory.GREEK),
        LatexSnippet("greek_phi", "ϕ", "\\phi", "\\phi", "", LatexCategory.GREEK),
        LatexSnippet("greek_varphi", "φ", "\\varphi", "\\varphi", "", LatexCategory.GREEK),
        LatexSnippet("greek_chi", "χ", "\\chi", "\\chi", "", LatexCategory.GREEK),
        LatexSnippet("greek_psi", "ψ", "\\psi", "\\psi", "", LatexCategory.GREEK),
        LatexSnippet("greek_omega", "ω", "\\omega", "\\omega", "", LatexCategory.GREEK),
        LatexSnippet("greek_Gamma", "Γ", "\\Gamma", "\\Gamma", "", LatexCategory.GREEK),
        LatexSnippet("greek_Delta", "Δ", "\\Delta", "\\Delta", "", LatexCategory.GREEK),
        LatexSnippet("greek_Theta", "Θ", "\\Theta", "\\Theta", "", LatexCategory.GREEK),
        LatexSnippet("greek_Lambda", "Λ", "\\Lambda", "\\Lambda", "", LatexCategory.GREEK),
        LatexSnippet("greek_Xi", "Ξ", "\\Xi", "\\Xi", "", LatexCategory.GREEK),
        LatexSnippet("greek_Pi", "Π", "\\Pi", "\\Pi", "", LatexCategory.GREEK),
        LatexSnippet("greek_Sigma", "Σ", "\\Sigma", "\\Sigma", "", LatexCategory.GREEK),
        LatexSnippet("greek_Upsilon", "Υ", "\\Upsilon", "\\Upsilon", "", LatexCategory.GREEK),
        LatexSnippet("greek_Phi", "Φ", "\\Phi", "\\Phi", "", LatexCategory.GREEK),
        LatexSnippet("greek_Psi", "Ψ", "\\Psi", "\\Psi", "", LatexCategory.GREEK),
        LatexSnippet("greek_Omega", "Ω", "\\Omega", "\\Omega", "", LatexCategory.GREEK)
    )

    private val operatorSnippets: List<LatexSnippet> = listOf(
        LatexSnippet("op_cdot", "·", "\\cdot", "\\cdot", "", LatexCategory.OPERATORS),
        LatexSnippet("op_times", "×", "\\times", "\\times", "", LatexCategory.OPERATORS),
        LatexSnippet("op_div", "÷", "\\div", "\\div", "", LatexCategory.OPERATORS),
        LatexSnippet("op_pm", "±", "\\pm", "\\pm", "", LatexCategory.OPERATORS),
        LatexSnippet("op_mp", "∓", "\\mp", "\\mp", "", LatexCategory.OPERATORS),
        LatexSnippet("op_lt", "<", "", "<", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_less_than),
        LatexSnippet("op_gt", ">", "", ">", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_greater_than),
        LatexSnippet("op_ll", "≪", "\\ll", "\\ll", "", LatexCategory.OPERATORS),
        LatexSnippet("op_gg", "≫", "\\gg", "\\gg", "", LatexCategory.OPERATORS),
        LatexSnippet("op_slash", "/", "", "/", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_slash),
        LatexSnippet("op_star", "*", "", "*", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_asterisk),
        LatexSnippet("op_bang", "!", "", "!", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_factorial),
        LatexSnippet("op_prime", "'", "", "'", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_prime),
        LatexSnippet("op_dot", ".", "", ".", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_decimal_point),
        LatexSnippet("op_pipe", "|", "", "|", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_vertical_bar),
        LatexSnippet("op_mid", "∣", "\\mid", "\\mid ", "", LatexCategory.OPERATORS),
        LatexSnippet("op_col_sep", "&", "", "& ", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_column_separator),
        LatexSnippet("op_row_break", "\\\\", "", "\\\\ ", "", LatexCategory.OPERATORS, hintRes = R.string.keyboard_math_line_break),
        LatexSnippet("op_circ", "∘", "\\circ", "\\circ", "", LatexCategory.OPERATORS),
        LatexSnippet("op_bullet", "•", "\\bullet", "\\bullet", "", LatexCategory.OPERATORS),
        LatexSnippet("op_otimes", "⊗", "\\otimes", "\\otimes", "", LatexCategory.OPERATORS),
        LatexSnippet("op_oplus", "⊕", "\\oplus", "\\oplus", "", LatexCategory.OPERATORS),
        LatexSnippet("op_odot", "⊙", "\\odot", "\\odot", "", LatexCategory.OPERATORS),
        LatexSnippet("op_prod", "∏", "\\prod", "\\prod_{", "}^{}", LatexCategory.OPERATORS),
        LatexSnippet("op_coprod", "∐", "\\coprod", "\\coprod_{", "}^{}", LatexCategory.OPERATORS),
        LatexSnippet("op_equiv", "≡", "\\equiv", "\\equiv", "", LatexCategory.OPERATORS),
        LatexSnippet("op_sim", "∼", "\\sim", "\\sim", "", LatexCategory.OPERATORS),
        LatexSnippet("op_simeq", "≃", "\\simeq", "\\simeq", "", LatexCategory.OPERATORS),
        LatexSnippet("op_cong", "≅", "\\cong", "\\cong", "", LatexCategory.OPERATORS),
        LatexSnippet("op_propto", "∝", "\\propto", "\\propto", "", LatexCategory.OPERATORS),
        LatexSnippet("op_perp", "⊥", "\\perp", "\\perp", "", LatexCategory.OPERATORS),
        LatexSnippet("op_parallel", "∥", "\\parallel", "\\parallel", "", LatexCategory.OPERATORS),
        LatexSnippet("op_in", "∈", "\\in", "\\in", "", LatexCategory.OPERATORS),
        LatexSnippet("op_notin", "∉", "\\notin", "\\notin", "", LatexCategory.OPERATORS),
        LatexSnippet("op_subset", "⊂", "\\subset", "\\subset", "", LatexCategory.OPERATORS),
        LatexSnippet("op_subseteq", "⊆", "\\subseteq", "\\subseteq", "", LatexCategory.OPERATORS),
        LatexSnippet("op_supset", "⊃", "\\supset", "\\supset", "", LatexCategory.OPERATORS),
        LatexSnippet("op_supseteq", "⊇", "\\supseteq", "\\supseteq", "", LatexCategory.OPERATORS),
        LatexSnippet("op_cup", "∪", "\\cup", "\\cup", "", LatexCategory.OPERATORS),
        LatexSnippet("op_cap", "∩", "\\cap", "\\cap", "", LatexCategory.OPERATORS),
        LatexSnippet("op_emptyset", "∅", "\\emptyset", "\\emptyset", "", LatexCategory.OPERATORS),
        LatexSnippet("op_forall", "∀", "\\forall", "\\forall", "", LatexCategory.OPERATORS),
        LatexSnippet("op_exists", "∃", "\\exists", "\\exists", "", LatexCategory.OPERATORS),
        LatexSnippet("op_neg", "¬", "\\neg", "\\neg", "", LatexCategory.OPERATORS),
        LatexSnippet("op_land", "∧", "\\land", "\\land", "", LatexCategory.OPERATORS),
        LatexSnippet("op_lor", "∨", "\\lor", "\\lor", "", LatexCategory.OPERATORS),
        LatexSnippet("op_mapsto", "↦", "\\mapsto", "\\mapsto", "", LatexCategory.OPERATORS),
        LatexSnippet("op_setminus", "∖", "\\setminus", "\\setminus", "", LatexCategory.OPERATORS)
    )

    private val structureSnippets: List<LatexSnippet> = listOf(
        LatexSnippet("struct_frac", "a/b", "\\frac", "\\frac{", "}{}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_dfrac", "A/B", "\\dfrac", "\\dfrac{", "}{}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_sqrt", "√x", "\\sqrt", "\\sqrt{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_nroot", "ⁿ√x", "\\sqrt[n]", "\\sqrt[", "]{}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_binom", "C(n,k)", "\\binom", "\\binom{", "}{}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_col_sep", "&", "", "& ", "", LatexCategory.STRUCTURES, hintRes = R.string.keyboard_column_separator),
        LatexSnippet("struct_row_break", "\\\\", "", "\\\\ ", "", LatexCategory.STRUCTURES, hintRes = R.string.keyboard_math_line_break),
        LatexSnippet("struct_parens", "()", "", "(", ")", LatexCategory.STRUCTURES, hintRes = R.string.keyboard_parentheses),
        LatexSnippet("struct_brackets", "[x]", "", "[", "]", LatexCategory.STRUCTURES, hintRes = R.string.keyboard_square_brackets),
        LatexSnippet("struct_abs", "|x|", "", "\\left| ", " \\right|", LatexCategory.STRUCTURES, hintRes = R.string.keyboard_absolute_value),
        LatexSnippet("struct_norm", "‖x‖", "", "\\left\\| ", " \\right\\|", LatexCategory.STRUCTURES, hintRes = R.string.keyboard_norm),
        LatexSnippet("struct_vec", "x⃗", "\\vec", "\\vec{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_hat", "x̂", "\\hat", "\\hat{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_bar", "x̄", "\\bar", "\\bar{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_tilde", "x̃", "\\tilde", "\\tilde{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_dot", "ẋ", "\\dot", "\\dot{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_ddot", "ẍ", "\\ddot", "\\ddot{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_overline", "x̅", "\\overline", "\\overline{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_underline", "x̲", "\\underline", "\\underline{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_mathbf", "𝐁", "\\mathbf", "\\mathbf{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_mathbb", "ℝ", "\\mathbb", "\\mathbb{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_mathcal", "𝒞", "\\mathcal", "\\mathcal{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_mathrm", "rm", "\\mathrm", "\\mathrm{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_text", "Aa", "\\text", "\\text{", "}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_lr_paren", "(·)", "\\left(", "\\left(", "\\right)", LatexCategory.STRUCTURES),
        LatexSnippet("struct_lr_bracket", "[·]", "\\left[", "\\left[", "\\right]", LatexCategory.STRUCTURES),
        LatexSnippet("struct_lr_brace", "{·}", "\\left\\{", "\\left\\{", "\\right\\}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_matrix", "M", "matrix", "\\begin{matrix}\n", "\n\\end{matrix}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_pmatrix", "(M)", "pmatrix", "\\begin{pmatrix}\n", "\n\\end{pmatrix}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_bmatrix", "[M]", "bmatrix", "\\begin{bmatrix}\n", "\n\\end{bmatrix}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_cases", "{⋯", "cases", "\\begin{cases}\n", "\n\\end{cases}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_align", "≡≡", "align", "\\begin{align}\n", "\n\\end{align}", LatexCategory.STRUCTURES),
        LatexSnippet("struct_dots", "…", "\\dots", "\\dots", "", LatexCategory.STRUCTURES),
        LatexSnippet("struct_cdots", "⋯", "\\cdots", "\\cdots", "", LatexCategory.STRUCTURES),
        LatexSnippet("struct_vdots", "⋮", "\\vdots", "\\vdots", "", LatexCategory.STRUCTURES),
        LatexSnippet("struct_ddots", "⋱", "\\ddots", "\\ddots", "", LatexCategory.STRUCTURES)
    )

    private val calculusSnippets: List<LatexSnippet> = listOf(
        LatexSnippet("calc_pderiv", "∂/∂", "", "\\frac{\\partial ", "}{\\partial }", LatexCategory.CALCULUS, hintRes = R.string.keyboard_partial_derivative),
        LatexSnippet("calc_deriv", "d/dx", "", "\\frac{d", "}{dx}", LatexCategory.CALCULUS, hintRes = R.string.keyboard_derivative),
        LatexSnippet("calc_prime", "'", "", "'", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_first_derivative),
        LatexSnippet("calc_dprime", "''", "", "''", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_second_derivative),
        LatexSnippet("calc_fact", "!", "", "!", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_factorial),
        LatexSnippet("calc_int", "∫ₐᵇ", "\\int", "\\int_{", "}^{}", LatexCategory.CALCULUS),
        LatexSnippet("calc_iint", "∬", "\\iint", "\\iint_{", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_oint", "∮", "\\oint", "\\oint_{", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_eval_bar", "|ₐᵇ", "", "\\Big|_{", "}^{}", LatexCategory.CALCULUS, hintRes = R.string.keyboard_evaluate_at_bounds),
        LatexSnippet("calc_lim_x", "lim→", "\\lim_x", "\\lim_{x\\to ", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_sum_i", "∑ᵢ", "\\sum_i", "\\sum_{i=1}^{", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_prod_i", "∏ᵢ", "\\prod_i", "\\prod_{i=1}^{", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_nabla", "∇", "\\nabla", "\\nabla", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_laplacian", "Δ", "\\Delta", "\\Delta", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_argmax", "argmax", "\\arg\\max", "\\arg\\max_{", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_argmin", "argmin", "\\arg\\min", "\\arg\\min_{", "}", LatexCategory.CALCULUS),
        LatexSnippet("calc_expect", "𝔼[·]", "", "\\mathbb{E}\\left[", "\\right]", LatexCategory.CALCULUS, hintRes = R.string.keyboard_expected_value),
        LatexSnippet("calc_prob", "ℙ(·)", "", "\\mathbb{P}\\left(", "\\right)", LatexCategory.CALCULUS, hintRes = R.string.keyboard_probability),
        LatexSnippet("calc_var", "Var", "", "\\mathrm{Var}(", ")", LatexCategory.CALCULUS, hintRes = R.string.keyboard_variance),
        LatexSnippet("calc_cov", "Cov", "", "\\mathrm{Cov}(", ")", LatexCategory.CALCULUS, hintRes = R.string.keyboard_covariance),
        LatexSnippet("calc_mid", "∣", "", " \\mid ", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_conditional_mid),
        LatexSnippet("calc_pipe", "|", "", "|", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_vertical_bar),
        LatexSnippet("calc_reals", "ℝ", "\\mathbb{R}", "\\mathbb{R}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_naturals", "ℕ", "\\mathbb{N}", "\\mathbb{N}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_integers", "ℤ", "\\mathbb{Z}", "\\mathbb{Z}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_complex", "ℂ", "\\mathbb{C}", "\\mathbb{C}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_loss", "ℒ", "\\mathcal{L}", "\\mathcal{L}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_big_o", "𝒪(·)", "\\mathcal{O}", "\\mathcal{O}(", ")", LatexCategory.CALCULUS),
        LatexSnippet("calc_normal_dist", "~𝒩", "", "\\sim \\mathcal{N}(", ")", LatexCategory.CALCULUS, hintRes = R.string.keyboard_normal_distribution),
        LatexSnippet("calc_transpose", "ᵀ", "^{\\top}", "^{\\top}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_dagger", "†", "^{\\dagger}", "^{\\dagger}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_inverse", "⁻¹", "^{-1}", "^{-1}", "", LatexCategory.CALCULUS),
        LatexSnippet("calc_l2_norm", "‖·‖₂", "", "\\|", "\\|_2", LatexCategory.CALCULUS, hintRes = R.string.keyboard_l2_norm),
        LatexSnippet("calc_inner_prod", "⟨·,·⟩", "", "\\langle ", ", \\rangle", LatexCategory.CALCULUS, hintRes = R.string.keyboard_inner_product),
        LatexSnippet("calc_lt", "<", "", "<", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_less_than),
        LatexSnippet("calc_gt", ">", "", ">", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_greater_than),
        LatexSnippet("calc_dot", ".", "", ".", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_decimal_point),
        LatexSnippet("calc_slash", "/", "", "/", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_slash),
        LatexSnippet("calc_col_sep", "&", "", "& ", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_alignment),
        LatexSnippet("calc_row_break", "\\\\", "", "\\\\ ", "", LatexCategory.CALCULUS, hintRes = R.string.keyboard_line_break)
    )

    private val utilitySnippets: List<LatexSnippet> = listOf(
        LatexSnippet("util_bslash", "\\", "", "\\", "", LatexCategory.COMMON, hintRes = R.string.keyboard_backslash),
        LatexSnippet("util_braces", "{}", "", "{", "}", LatexCategory.COMMON, hintRes = R.string.keyboard_braces),
        LatexSnippet("util_sup", "xⁿ", "^{}", "^{", "}", LatexCategory.COMMON),
        LatexSnippet("util_sub", "xₙ", "_{}", "_{", "}", LatexCategory.COMMON)
    )

    val allSnippets: List<LatexSnippet> =
        commonSnippets + greekSnippets + operatorSnippets + structureSnippets + calculusSnippets

    private val snippetById: Map<String, LatexSnippet> = buildMap(allSnippets.size + utilitySnippets.size) {
        for (snippet in utilitySnippets) {
            put(snippet.id, snippet)
        }
        for (snippet in allSnippets) {
            put(snippet.id, snippet)
        }
    }

    fun findById(id: String): LatexSnippet? = snippetById[id]

    fun snippetsForCategory(
        category: LatexCategory,
        recentIds: List<String>
    ): List<LatexSnippet> = when (category) {
        LatexCategory.COMMON -> commonSnippets
        LatexCategory.GREEK -> greekSnippets
        LatexCategory.OPERATORS -> operatorSnippets
        LatexCategory.STRUCTURES -> structureSnippets
        LatexCategory.CALCULUS -> calculusSnippets
        LatexCategory.RECENT -> recentIds.asSequence()
            .distinct()
            .mapNotNull { findById(it) }
            .toList()
    }
}

internal val LATEX_QUICK_MATH_VARS: List<String> = listOf(
    "x", "y", "z", "n", "k", "i", "j", "t",
    "a", "b", "c", "f",
    "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
    ".", "=", "+", "-", "/", "*", "<", ">", "'", "!",
    "&", "\\\\", "|", "(", ")", "[", "]", ","
)

private val LATEX_QWERTY_DIGITS: List<String> = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
private val LATEX_QWERTY_ROW0_EXTRA_OPS: List<String> = listOf(
    "+", "-", "/", "'", "&", "<", ">", "|", "[", "]", "*", "!", ",", "(", ")"
)
private val LATEX_QWERTY_SYM_PAGE_ROW0: List<String> = listOf(
    "+", "-", "/", "'", "&", "<", ">", "|", "[", "]"
)
private val LATEX_QWERTY_ROW_1: List<String> = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
private val LATEX_QWERTY_ROW_2: List<String> = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "=")
private val LATEX_QWERTY_ROW_3_LETTERS: List<String> = listOf("z", "x", "c", "v", "b", "n", "m")

@Composable
internal fun LatexSnippetKeyCell(
    snippet: LatexSnippet,
    colors: NeximePalette,
    isCompact: Boolean,
    isUltraCompact: Boolean,
    keyHeight: Dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val hint = snippet.hintRes?.let { stringResource(it) } ?: snippet.hint
    val shape = RoundedCornerShape(8.dp)
    val displayFontSize = when {
        snippet.display.length >= 5 -> if (isUltraCompact) 10.sp else if (isCompact) 11.sp else 12.sp
        snippet.display.length >= 3 -> if (isUltraCompact) 11.sp else if (isCompact) 12.5.sp else 13.5.sp
        else -> if (isUltraCompact) 13.sp else if (isCompact) 15.sp else 17.sp
    }
    val displayLineHeight = when {
        snippet.display.length >= 5 -> if (isUltraCompact) 11.sp else if (isCompact) 12.5.sp else 13.5.sp
        snippet.display.length >= 3 -> if (isUltraCompact) 12.sp else if (isCompact) 14.sp else 15.sp
        else -> if (isUltraCompact) 14.sp else if (isCompact) 17.sp else 19.sp
    }

    Column(
        modifier = modifier
            .height(keyHeight)
            .clip(shape)
            .background(colors.letterKeyBg)
            .then(
                if (colors.showKeyBorders) {
                    Modifier.border(0.6.dp, colors.divider.copy(alpha = 0.65f), shape)
                } else {
                    Modifier
                }
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "${snippet.display} $hint"
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 3.dp, vertical = if (isUltraCompact) 1.dp else 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = snippet.display,
            color = colors.keyLabel,
            fontSize = displayFontSize,
            fontWeight = FontWeight.SemiBold,
            lineHeight = displayLineHeight,
            maxLines = 1,
            overflow = TextOverflow.Clip
        )
        if (!isUltraCompact) {
            Text(
                text = hint,
                color = colors.keyHintLabel,
                fontSize = if (isCompact) 8.5.sp else 9.sp,
                lineHeight = if (isCompact) 9.5.sp else 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun LatexUtilityTextKey(
    label: String,
    contentDescription: String,
    bg: Color,
    fg: Color,
    isCompact: Boolean,
    fontWeight: FontWeight = FontWeight.Medium,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .padding(horizontal = 1.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = if (isCompact) 10.5.sp else 12.sp,
            fontWeight = fontWeight,
            maxLines = 1,
            overflow = TextOverflow.Clip
        )
    }
}

@Composable
internal fun LatexInlineMathQwertyGrid(
    shiftState: LatexMathShiftState,
    onCycleShift: () -> Unit,
    onCommitDirect: (String) -> Unit,
    colors: NeximePalette,
    isCompact: Boolean,
    isUltraCompact: Boolean,
    modifier: Modifier = Modifier
) {
    val uiResources = LocalResources.current
    val gap = when {
        isUltraCompact -> 1.5.dp
        isCompact -> 2.5.dp
        else -> 3.5.dp
    }
    val keyShape = RoundedCornerShape(7.dp)
    val shiftUpper = shiftState != LatexMathShiftState.OFF
    val isCapsLock = shiftState == LatexMathShiftState.CAPS_LOCK
    var mathSymPage by remember { mutableStateOf(false) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        // Row 0: Either 10-column digits (`1..0`) with horizontal scroll to `+ - / ' & < > | [ ]`,
        // OR 10-column pinned math symbols (`+ - / ' & < > | [ ]`) when `符` is toggled.
        BoxWithConstraints(
            modifier = Modifier
                .weight(0.92f)
                .fillMaxWidth()
        ) {
            if (mathSymPage) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    LATEX_QWERTY_SYM_PAGE_ROW0.forEach { sym ->
                        LatexMathDirectKey(
                            label = sym,
                            bg = colors.modifierKeyBg,
                            fg = colors.keyLabel,
                            isCompact = isCompact,
                            isUltraCompact = isUltraCompact,
                            shape = keyShape,
                            modifier = Modifier.weight(1f),
                            onClick = { onCommitDirect(sym) }
                        )
                    }
                }
            } else {
                val cellWidth = ((maxWidth - gap * 9) / 10).coerceAtLeast(26.dp)
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    LATEX_QWERTY_DIGITS.forEach { d ->
                        LatexMathDirectKey(
                            label = d,
                            bg = colors.modifierKeyBg.copy(alpha = 0.8f),
                            fg = colors.keyLabel,
                            isCompact = isCompact,
                            isUltraCompact = isUltraCompact,
                            shape = keyShape,
                            modifier = Modifier.width(cellWidth),
                            onClick = { onCommitDirect(d) }
                        )
                    }
                    LATEX_QWERTY_ROW0_EXTRA_OPS.forEach { sym ->
                        LatexMathDirectKey(
                            label = sym,
                            bg = colors.modifierKeyBg,
                            fg = colors.keyLabel,
                            isCompact = isCompact,
                            isUltraCompact = isUltraCompact,
                            shape = keyShape,
                            modifier = Modifier.width(cellWidth),
                            onClick = { onCommitDirect(sym) }
                        )
                    }
                }
            }
        }

        // Row 1: q..p (10 keys)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            LATEX_QWERTY_ROW_1.forEach { ch ->
                val out = if (shiftUpper) ch.uppercase() else ch
                LatexMathDirectKey(
                    label = out,
                    bg = colors.letterKeyBg,
                    fg = colors.keyLabel,
                    isCompact = isCompact,
                    isUltraCompact = isUltraCompact,
                    shape = keyShape,
                    modifier = Modifier.weight(1f),
                    onClick = { onCommitDirect(out) }
                )
            }
        }

        // Row 2: a..l + `=` (10 keys)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            LATEX_QWERTY_ROW_2.forEach { ch ->
                val isLetter = ch.length == 1 && ch[0] in 'a'..'z'
                val out = if (isLetter && shiftUpper) ch.uppercase() else ch
                LatexMathDirectKey(
                    label = out,
                    bg = if (isLetter) colors.letterKeyBg else colors.modifierKeyBg,
                    fg = colors.keyLabel,
                    isCompact = isCompact,
                    isUltraCompact = isUltraCompact,
                    shape = keyShape,
                    modifier = Modifier.weight(1f),
                    onClick = { onCommitDirect(out) }
                )
            }
        }

        // Row 3: 3-state Shift | z..m | `.` | `符`/`123` (10 keys)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            val shiftBg = when (shiftState) {
                LatexMathShiftState.OFF -> colors.modifierKeyBg
                LatexMathShiftState.ONCE -> colors.modifierActiveBg
                LatexMathShiftState.CAPS_LOCK -> colors.actionKeyBg
            }
            val shiftFg = when (shiftState) {
                LatexMathShiftState.OFF -> colors.keyLabel
                LatexMathShiftState.ONCE -> colors.modifierActiveContent
                LatexMathShiftState.CAPS_LOCK -> colors.actionKeyContent
            }
            val shiftStateDesc = when (shiftState) {
                LatexMathShiftState.OFF -> stringResource(R.string.keyboard_lowercase)
                LatexMathShiftState.ONCE -> stringResource(R.string.keyboard_capitalize_next_letter)
                LatexMathShiftState.CAPS_LOCK -> stringResource(R.string.keyboard_caps_lock)
            }

            Column(
                modifier = Modifier
                    .weight(1.15f)
                    .fillMaxHeight()
                    .clip(keyShape)
                    .background(shiftBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = uiResources.getString(R.string.keyboard_toggle_case)
                        stateDescription = shiftStateDesc
                        selected = shiftUpper
                    }
                    .clickable(onClick = onCycleShift),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (shiftUpper) NeximeIcons.ShiftFilled else NeximeIcons.ShiftOutline,
                    contentDescription = null,
                    tint = shiftFg,
                    modifier = Modifier.size(if (isUltraCompact) 12.dp else if (isCompact) 14.dp else 16.dp)
                )
                if (isCapsLock) {
                    Spacer(modifier = Modifier.height(1.dp))
                    Box(
                        modifier = Modifier
                            .size(width = 10.dp, height = 2.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(shiftFg)
                    )
                }
            }

            LATEX_QWERTY_ROW_3_LETTERS.forEach { ch ->
                val out = if (shiftUpper) ch.uppercase() else ch
                LatexMathDirectKey(
                    label = out,
                    bg = colors.letterKeyBg,
                    fg = colors.keyLabel,
                    isCompact = isCompact,
                    isUltraCompact = isUltraCompact,
                    shape = keyShape,
                    modifier = Modifier.weight(1f),
                    onClick = { onCommitDirect(out) }
                )
            }

            LatexMathDirectKey(
                label = ".",
                bg = colors.modifierKeyBg,
                fg = colors.keyLabel,
                isCompact = isCompact,
                isUltraCompact = isUltraCompact,
                shape = keyShape,
                modifier = Modifier.weight(0.95f),
                onClick = { onCommitDirect(".") }
            )

            Box(
                modifier = Modifier
                    .weight(1.05f)
                    .fillMaxHeight()
                    .clip(keyShape)
                    .background(if (mathSymPage) colors.modifierActiveBg else colors.modifierKeyBg)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = if (mathSymPage) uiResources.getString(R.string.keyboard_show_number_row) else uiResources.getString(R.string.keyboard_show_math_symbols_row)
                        selected = mathSymPage
                    }
                    .clickable { mathSymPage = !mathSymPage },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (mathSymPage) "123" else stringResource(R.string.keyboard_math_symbol_key),
                    color = if (mathSymPage) colors.modifierActiveContent else colors.keyLabel,
                    fontSize = if (isUltraCompact) 10.sp else if (isCompact) 11.sp else 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun LatexMathDirectKey(
    label: String,
    bg: Color,
    fg: Color,
    isCompact: Boolean,
    isUltraCompact: Boolean,
    shape: RoundedCornerShape,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalNeximeColors.current
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .then(
                if (colors.showKeyBorders) {
                    Modifier.border(0.55.dp, colors.divider.copy(alpha = 0.6f), shape)
                } else {
                    Modifier
                }
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = label
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = if (isUltraCompact) 11.sp else if (isCompact) 13.sp else 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}
