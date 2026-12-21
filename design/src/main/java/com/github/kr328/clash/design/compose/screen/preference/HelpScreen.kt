package com.github.kr328.clash.design.compose.screen.preference

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.compose.preference.ComposePreferenceScreenState
import com.github.kr328.clash.design.compose.preference.LiquidPreferenceScreen
import com.github.kr328.clash.design.preference.category
import com.github.kr328.clash.design.preference.clickable
import com.github.kr328.clash.design.preference.preferenceScreen
import com.github.kr328.clash.design.preference.tips
import kotlinx.coroutines.CoroutineScope

fun buildHelpPreferenceState(
    scope: CoroutineScope,
    context: Context,
    openLink: (Uri) -> Unit,
): ComposePreferenceScreenState {
    return scope.preferenceScreen(context) {
        tips(R.string.tips_help)

        category(R.string.document)

        // 移除已失效的旧版 Dreamacro/clash/wiki 入口，统一指向 ClashMeta/mihomo 官方文档站点
        clickable(
            title = R.string.clash_meta_wiki,
            summary = R.string.clash_meta_wiki_url,
        ) {
            clicked {
                openLink(Uri.parse(context.getString(R.string.clash_meta_wiki_url)))
            }
        }

        category(R.string.sources)

        clickable(
            title = R.string.clash_meta_liquid,
            summary = R.string.clash_meta_liquid_github_url,
        ) {
            clicked {
                openLink(Uri.parse(context.getString(R.string.clash_meta_liquid_github_url)))
            }
        }

        clickable(
            title = R.string.clash_meta_core,
            summary = R.string.clash_meta_core_url,
        ) {
            clicked {
                openLink(Uri.parse(context.getString(R.string.clash_meta_core_url)))
            }
        }

        clickable(
            title = R.string.clash_meta_for_android,
            summary = R.string.meta_github_url,
        ) {
            clicked {
                openLink(Uri.parse(context.getString(R.string.meta_github_url)))
            }
        }
    }.state
}

/**
 * 可复用的 Compose “帮助” 页面入口。
 */
@Composable
fun HelpScreen(
    screenState: ComposePreferenceScreenState,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LiquidPreferenceScreen(
        title = stringResource(R.string.help),
        state = screenState,
        onBackClick = onBackClick,
        useLightweightCards = false,
        modifier = modifier,
    )
}
