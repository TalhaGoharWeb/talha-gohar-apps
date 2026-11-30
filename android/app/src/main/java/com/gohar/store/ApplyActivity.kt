package com.gohar.store

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.gohar.store.databinding.ActivityApplyBinding

/**
 * Invite-only application form (Maliki Fiqh Book Admin). Same fields
 * as the web store's form, same mailto submission: the app sends
 * nothing itself — submit opens the visitor's email app with the
 * application prefilled to muhaqqiqcreates@gmail.com, and the
 * visitor presses Send there. Dropdown answers are stored as their
 * English values in the email, whatever the UI language is.
 */
class ApplyActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApplyBinding

    /** English value to Urdu display, per dropdown. */
    private val backgroundOptions = listOf(
        "New to Maliki fiqh" to "مالکی فقہ سے نیا تعارف",
        "Student — learning Maliki fiqh" to "طالب علم — مالکی فقہ سیکھ رہا ہوں",
        "Advanced student / teacher" to "اعلیٰ طالب علم / استاد",
        "Scholar / mufti" to "عالم / مفتی",
    )
    private val arabicOptions = listOf(
        "Basic reading" to "بنیادی مطالعہ",
        "Read and understand with a dictionary" to "لغت کے ساتھ پڑھ اور سمجھ سکتا ہوں",
        "Fluent — read classical texts directly" to "رواں — کلاسیکی کتب براہ راست پڑھ سکتا ہوں",
    )
    private val urduOptions = listOf(
        "Basic" to "بنیادی",
        "Fluent reading and writing" to "روانی سے پڑھنا اور لکھنا",
        "Native / professional writer" to "مادری زبان / پیشہ ور مصنف",
    )
    private val bookOptions = listOf(
        "Mukhtasar al-Akhdari (current book)" to "مختصر الاخضری (موجودہ کتاب)",
        "Another Maliki book" to "کوئی اور مالکی کتاب",
    )
    private val timeOptions = listOf(
        "A few hours a week" to "ہفتے میں چند گھنٹے",
        "About an hour a day" to "روزانہ تقریباً ایک گھنٹہ",
        "More than an hour a day" to "روزانہ ایک گھنٹے سے زیادہ",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityApplyBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        setupDropdown(binding.editBackground, backgroundOptions)
        setupDropdown(binding.editArabic, arabicOptions)
        setupDropdown(binding.editUrdu, urduOptions)
        setupDropdown(binding.editBook, bookOptions)
        setupDropdown(binding.editTime, timeOptions)

        binding.submitButton.setOnClickListener { submit() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /** Exposed dropdown showing the current locale's text; typing is
     * off (inputType="none" in the layout), so the field can only
     * hold a listed option and the English value lookup below always
     * finds it. Urdu rows get Nastaleeq explicitly — dropdown rows
     * are created in code, like AdminEditActivity's category lists. */
    private fun setupDropdown(
        field: MaterialAutoCompleteTextView,
        options: List<Pair<String, String>>,
    ) {
        val urdu = StoreApp.useUrdu()
        val display = options.map { if (urdu) it.second else it.first }
        field.setAdapter(
            object : ArrayAdapter<String>(
                this, android.R.layout.simple_list_item_1, display,
            ) {
                override fun getView(
                    position: Int,
                    convertView: View?,
                    parent: ViewGroup,
                ): View {
                    val view = super.getView(position, convertView, parent)
                    if (urdu) (view as? TextView)?.let { applyUrduFontIfNeeded(it) }
                    return view
                }
            },
        )
    }

    /** The English value behind a dropdown's current display text. */
    private fun dropdownValue(
        field: MaterialAutoCompleteTextView,
        options: List<Pair<String, String>>,
    ): String? {
        val picked = field.text?.toString().orEmpty()
        if (picked.isEmpty()) return null
        val urdu = StoreApp.useUrdu()
        return options.firstOrNull {
            (if (urdu) it.second else it.first) == picked
        }?.first
    }

    private fun requiredText(
        layout: TextInputLayout,
        field: TextInputEditText,
    ): String? {
        val value = field.text?.toString()?.trim().orEmpty()
        return if (value.isEmpty()) {
            layout.error = getString(R.string.apply_error_required)
            null
        } else {
            layout.error = null
            value
        }
    }

    private fun requiredDropdown(
        layout: TextInputLayout,
        field: MaterialAutoCompleteTextView,
        options: List<Pair<String, String>>,
    ): String? {
        val value = dropdownValue(field, options)
        return if (value == null) {
            layout.error = getString(R.string.apply_error_required)
            null
        } else {
            layout.error = null
            value
        }
    }

    private fun submit() {
        var firstInvalid: View? = null
        fun markInvalid(view: View) {
            if (firstInvalid == null) firstInvalid = view
        }

        val name = requiredText(binding.nameLayout, binding.editName)
        if (name == null) markInvalid(binding.editName)

        val whatsappRaw = binding.editWhatsapp.text?.toString().orEmpty()
        val whatsapp = whatsappRaw.replace(Regex("[\\s\\-()]"), "")
        val whatsappOk = when {
            whatsapp.isEmpty() -> {
                binding.whatsappLayout.error = getString(R.string.apply_error_required)
                markInvalid(binding.editWhatsapp)
                false
            }
            !WHATSAPP_REGEX.matches(whatsapp) -> {
                binding.whatsappLayout.error = getString(R.string.apply_error_whatsapp)
                markInvalid(binding.editWhatsapp)
                false
            }
            else -> {
                binding.whatsappLayout.error = null
                true
            }
        }

        val email = binding.editEmail.text?.toString()?.trim().orEmpty()

        val background = requiredDropdown(binding.backgroundLayout, binding.editBackground, backgroundOptions)
        if (background == null) markInvalid(binding.editBackground)
        val arabic = requiredDropdown(binding.arabicLayout, binding.editArabic, arabicOptions)
        if (arabic == null) markInvalid(binding.editArabic)
        val urdu = requiredDropdown(binding.urduLayout, binding.editUrdu, urduOptions)
        if (urdu == null) markInvalid(binding.editUrdu)
        val book = requiredDropdown(binding.bookLayout, binding.editBook, bookOptions)
        if (book == null) markInvalid(binding.editBook)
        val time = requiredDropdown(binding.timeLayout, binding.editTime, timeOptions)
        if (time == null) markInvalid(binding.editTime)

        val tr1 = requiredText(binding.tr1Layout, binding.editTr1)
        if (tr1 == null) markInvalid(binding.editTr1)
        val tr2 = requiredText(binding.tr2Layout, binding.editTr2)
        if (tr2 == null) markInvalid(binding.editTr2)
        val sharh = requiredText(binding.sharhLayout, binding.editSharh)
        if (sharh == null) markInvalid(binding.editSharh)
        val notes = binding.editNotes.text?.toString()?.trim().orEmpty()

        if (name == null || !whatsappOk || background == null || arabic == null ||
            urdu == null || book == null || time == null ||
            tr1 == null || tr2 == null || sharh == null
        ) {
            firstInvalid?.requestFocus()
            return
        }

        val subject = "Maliki Fiqh Book Admin — Access request: $name"
        val body = listOf(
            "Name: $name",
            "WhatsApp: $whatsapp",
            "Email: ${email.ifEmpty { "-" }}",
            "Maliki fiqh background: $background",
            "Arabic: $arabic",
            "Urdu: $urdu",
            "Book: $book",
            "Time: $time",
            "",
            "Test line 1 (Arabic): ${getString(R.string.apply_test_line1)}",
            "Translation 1 (Urdu): $tr1",
            "",
            "Test line 2 (Arabic): ${getString(R.string.apply_test_line2)}",
            "Translation 2 (Urdu): $tr2",
            "",
            "Sharh sample (Urdu): $sharh",
            "",
            "Anything else: ${notes.ifEmpty { "-" }}",
        ).joinToString("\n")

        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:${getString(R.string.author_email)}")
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(intent)
            binding.sentNote.visibility = View.VISIBLE
        } catch (_: ActivityNotFoundException) {
            ToastHelper.show(this, ToastHelper.Type.ERROR, R.string.apply_no_email_app)
        }
    }

    companion object {
        /** Same rule as the web form: +country code, 8–15 digits. */
        val WHATSAPP_REGEX = Regex("^\\+[1-9]\\d{7,14}$")
    }
}
