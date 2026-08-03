package zoli.couchbaseftsdemo.place;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class Review {

    private String author;
    private int rating;
    private String comment;
}
