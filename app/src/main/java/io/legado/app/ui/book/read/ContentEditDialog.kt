package io.legado.app.ui.book.read

import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppPattern
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookChapter
import io.legado.app.databinding.DialogContentEditBinding
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.ReadBook
import io.legado.app.utils.applyTint
import io.legado.app.utils.sendToClip
import io.legado.app.utils.setLayout
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 内容编辑
 */
class ContentEditDialog : BaseDialogFragment(R.layout.dialog_content_edit) {

    val binding by viewBinding(DialogContentEditBinding::bind)
    val viewModel by viewModels<ContentEditViewModel>()

    override fun onStart() {
        super.onStart()
        setLayout(1f, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.title = ReadBook.curTextChapter?.title
        initMenu()
        binding.toolBar.setOnClickListener {
            lifecycleScope.launch {
                val book = ReadBook.book ?: return@launch
                val chapter = withContext(IO) {
                    appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
                } ?: return@launch
                editTitle(chapter)
            }
        }
        viewModel.loadStateLiveData.observe(viewLifecycleOwner) {
            if (it) {
                binding.rlLoading.visible()
            } else {
                binding.rlLoading.gone()
            }
        }
        viewModel.initContent { content ->
            binding.contentView.setText(content)
            binding.contentView.post {
                scrollToReadPosition(content)
            }
        }
    }

    /**
     * 滚动到上次阅读位置。
     *
     * 编辑器里的文本和阅读器排版后几乎一样，唯一区别是图片：
     *   - 编辑器：完整 <img src="..."> 标签（20-500+ 字符）
     *   - 排版后：1 字符（内嵌图片字 ▩ 或图片行占位 " "）
     *
     * 所以 ReadBook.durChapterPos（排版后偏移）直接用在编辑器里会偏移很大。
     *
     * 修正：遍历编辑器文本，每个图片标签按 1 字符算，
     * 当排版后偏移到达 durPos 时返回对应的原始位置。
     *
     * 已知偏差（可接受）：
     *   durChapterPos 来自 page.getPosByLineColumn，其中图片行的 charSize = 0
     *   （line.text 是 null），但 page.text 里图片行占 " "（1 字符），
     *   所以 durPos 比实际 page.text 偏移小「durPos 之前的图片行数」。
     *   一般章节图片 < 20 张，偏差 < 20 字符，视觉上 < 1 行。
     */
    private fun scrollToReadPosition(editorText: String) {
        val durPos = ReadBook.durChapterPos
        if (durPos <= 0 || editorText.isEmpty()) {
            binding.contentView.scrollTo(0, 0)
            return
        }

        val originalPos = mapTypesetPosToOriginal(editorText, durPos)
        val safePos = originalPos.coerceIn(0, editorText.length - 1)

        binding.contentView.post {
            val layout = binding.contentView.layout ?: return@post
            if (layout.text.isEmpty()) return@post
            val pos = safePos.coerceIn(0, layout.text.length - 1)
            val lineIndex = layout.getLineForOffset(pos)
            binding.contentView.scrollTo(0, layout.getLineTop(lineIndex))
        }
    }

    /**
     * 把排版后文本偏移（durPos）映射到编辑器原始文本位置。
     *
     * 排版时图片标签被替换成 1 字符，编辑器里是完整标签。
     * 算法：遍历编辑器文本，遇到图片标签就跳过其全部字符但排版偏移只 +1。
     */
    private fun mapTypesetPosToOriginal(editorText: String, durPos: Int): Int {
        // 一次扫描收集所有图片标签位置
        val imgRanges = ArrayList<Pair<Int, Int>>()
        val matcher = AppPattern.imgPattern.matcher(editorText)
        while (matcher.find()) {
            imgRanges.add(matcher.start() to matcher.end())
        }
        if (imgRanges.isEmpty()) {
            return durPos.coerceIn(0, editorText.length)
        }

        var origPos = 0
        var typesetPos = 0
        var imgIdx = 0

        while (origPos < editorText.length) {
            if (typesetPos >= durPos) return origPos

            if (imgIdx < imgRanges.size && imgRanges[imgIdx].first == origPos) {
                typesetPos++
                origPos = imgRanges[imgIdx].second
                imgIdx++
                continue
            }

            origPos++
            typesetPos++
        }

        return origPos
    }

    private fun initMenu() {
        binding.toolBar.inflateMenu(R.menu.content_edit)
        binding.toolBar.menu.applyTint(requireContext())
        binding.toolBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.menu_save -> {
                    save()
                    dismiss()
                }
                R.id.menu_reset -> viewModel.resetContent { content ->
                    binding.contentView.setText(content)
                    binding.contentView.post {
                        scrollToReadPosition(content)
                    }
                }
                R.id.menu_copy_all -> requireContext()
                    .sendToClip("${binding.toolBar.title}\n${binding.contentView.text}")
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun editTitle(chapter: BookChapter) {
        alert {
            setTitle(R.string.edit)
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater)
            alertBinding.editView.setText(chapter.title)
            setCustomView(alertBinding.root)
            okButton {
                chapter.title = alertBinding.editView.text.toString()
                lifecycleScope.launch {
                    withContext(IO) {
                        appDb.bookChapterDao.update(chapter)
                    }
                    binding.toolBar.title = chapter.getDisplayTitle()
                    ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
                }
            }
        }
    }

    private fun save() {
        val content = binding.contentView.text?.toString() ?: return
        Coroutine.async {
            val book = ReadBook.book ?: return@async
            val chapter = appDb.bookChapterDao
                .getChapter(book.bookUrl, ReadBook.durChapterIndex)
                ?: return@async
            BookHelp.saveText(book, chapter, content)
            ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        viewModel.originalContent = null
        viewModel.content = null
    }

    class ContentEditViewModel(application: Application) : BaseViewModel(application) {
        val loadStateLiveData = MutableLiveData<Boolean>()
        var content: String? = null
        var originalContent: String? = null

        fun initContent(success: (String) -> Unit) {
            execute {
                val book = ReadBook.book ?: return@execute null
                val chapter = appDb.bookChapterDao
                    .getChapter(book.bookUrl, ReadBook.durChapterIndex)
                    ?: return@execute null
                return@execute content ?: let {
                    val contentProcessor = ContentProcessor.get(book.name, book.origin)
                    val content = BookHelp.getContent(book, chapter) ?: return@let null
                    contentProcessor.getContent(book, chapter, content, includeTitle = false)
                        .toString()
                }
            }.onStart {
                loadStateLiveData.postValue(true)
            }.onSuccess {
                content = it
                if (originalContent == null) {
                    originalContent = it
                }
                success.invoke(it ?: "")
            }.onFinally {
                loadStateLiveData.postValue(false)
            }
        }

        fun resetContent(success: (String) -> Unit) {
            originalContent?.let { success.invoke(it) }
        }
    }

}