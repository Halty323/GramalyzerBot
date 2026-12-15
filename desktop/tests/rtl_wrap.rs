//! Wrapped Arabic and Persian lines stay inside their box when a Latin name or a number sits at the wrap point
//! (the fix in vendor/cosmic-text). Before it, a card's paragraph could run 30px past the card's edge.
use iced::advanced::graphics::text::Paragraph;
use iced::advanced::text::{Alignment, LineHeight, Paragraph as _, Shaping, Text, Wrapping};
use iced::{Font, Pixels, Size, alignment};

fn widest_line(content: &str, width: f32) -> f32 {
    let p = Paragraph::with_text(Text {
        content,
        bounds: Size::new(width, f32::INFINITY),
        size: Pixels(14.0),
        line_height: LineHeight::default(),
        font: Font::DEFAULT,
        align_x: Alignment::Default,
        align_y: alignment::Vertical::Top,
        shaping: Shaping::Advanced,
        wrapping: Wrapping::Word,
    });
    p.buffer().layout_runs().map(|run| run.glyphs.iter().map(|g| g.x + g.w).fold(0.0, f32::max)).fold(0.0, f32::max)
}

#[test]
fn mixed_direction_lines_fit_their_width() {
    let texts = [
        "منشورات Design Dispatch في هذه الساعة تحصل عادةً على 1.2× من التفاعل المعتاد.",
        "پست‌های Makers Club در این ساعت معمولاً ۱٫۲× تعامل همیشگی را می‌گیرند و 18:00 بهترین زمان است.",
        "الصق مفتاحًا مجانيًا من Groq أو Google AI Studio أو OpenRouter أو غيرها، أو شغّل نموذجًا محليًا عبر Ollama.",
        "Design Dispatch’s posts at this hour typically get 1.2× the usual engagement — منشورات القناة.",
    ];
    for content in texts {
        for width in (120..=560).step_by(2) {
            let width = width as f32;
            let widest = widest_line(content, width);
            assert!(widest <= width + 0.5, "{widest} > {width} for {content:?}");
        }
    }
}
