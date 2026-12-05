package me.rerere.rikkahub.room

/** Words a one-letter-off guess never takes for a name ("have" is not Hale, "very" is not Vera). */
internal val COMMON_WORDS: Set<String> = (
    "able also area away back ball band bank base bear beat been best bill bird blue boat body book born both call " +
        "came card care case cash cell city cold come cook cool core corn cost dark data date dead deal dear deep done door " +
        "down draw drop each easy else even ever face fact fail fair fall fast fear feel feet fell felt file fill film find " +
        "fine fire fish five flat food foot form four free from full fund gave girl give glad goes gone good guys hair half " +
        "hall hand hang hard hate have head hear heat held hell help here hero high hill hold hole home hope hour huge idea " +
        "into item join joke jump just keep kept kick kids kind king knew know lady lake land last late lazy lead left less " +
        "life lift like line link list live load lock long look lose loss lost love luck made mail main make male many mark " +
        "mass meal mean meet menu mind mine miss mode mood moon more most move much must name near neck need news next nice " +
        "nine none nope nose note okay once only open over pack page paid pain pair park part pass past path pick plan play " +
        "plus poor post pull pure push race rain rate read real rest rich ride ring rise risk road rock role roll room rule " +
        "safe said sale same save seat seem seen self sell send sent ship shop shot show shut sick side sign sing site size " +
        "skin slow snow soft sold some song soon sort spot star stay step stop such sure take talk tall task team tell term " +
        "test text than that them then they thin this time tiny told tone took tool tour town tree trip true turn type unit " +
        "upon used user very view vote wait wake walk wall want warm wash wave ways weak wear week well went were west what " +
        "when wide wife wild will wind wine wish with wood word work yeah year your zero " +
        "about above after again agree ahead alone along angry apply aside avoid aware awful basic beach begin being below " +
        "black blame board brain bread break bring broke brown build cable carry catch cause chair cheap check claim class " +
        "clean clear close cloud color could count court cover crazy crowd daily dance death doing doubt dream dress drink " +
        "drive early earth eight empty enjoy enter error event every exact extra faith false field fight final first floor " +
        "focus force fresh front funny glass going great green group guess guest happy heard heart heavy hello honey horse " +
        "hotel house human hurry image issue known large later laugh learn least leave legal level light limit local lucky " +
        "lunch major maybe might model money month mouth movie music never night noise north nurse offer often order other " +
        "owner paint paper party peace phone photo piece place plain plane plant plate point power press price print proud " +
        "quick quiet quite radio raise range reach ready right river round scale scene score sense serve seven shall shape " +
        "share sharp shift shirt shock short shout sight since sleep small smart smell smile solid sorry sound south space " +
        "speak speed spend sport stage stand start state still stock stone store storm story study stuff style sugar super " +
        "sweet table taste teach thank their there these thing think third those three throw tired today topic total touch " +
        "tough track trade train trust truth twice under until upset usual value video visit voice waste watch water where " +
        "which while white whole woman world worry worse worth would write wrong young yours " +
        "always answer anyone anyway around before better bottle budget called cannot change choose coffee common corner " +
        "couple course decide dinner doctor during either enough family father figure finish follow forget friend future " +
        "garden happen health honest inside listen little lovely matter member minute moment mother myself nobody normal " +
        "number office people person please pretty reason recent remain report result return review school second simple " +
        "single sister stable summer system thanks though ticket travel twenty unless useful wonder worker " +
        // One letter off the template members' names (Ward, Cora, Sable, Hale, Vera, Scout)
        "yard award warn cord cola coral usable pale kale stout spout halt tale verb wary warp wars coca corp cork coma " +
        "coda scott versa " +
        // ...and in his languages and AI talk ("hele yox", "hala yok", "vere bilersen", "Sora 2")
        "hele hala vere sora " +
        // Azerbaijani, Russian, Turkish
        "amma bəli hələ indi sonra necə niyə harda kimi yaxşı olar olsun deyil bunu onlar burda orda çünki artıq " +
        "если когда тоже очень можно нужно здесь сейчас потом почему какой тогда было есть будет просто ладно хорошо " +
        "вообще конечно только может evet hayır şimdi nasıl neden gibi değil olur tamam bence belki hadi çünkü artık zaten yani"
    ).split(' ').filter { it.isNotEmpty() }.toSet()
